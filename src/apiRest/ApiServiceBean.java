package apiRest;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.security.MessageDigest;
import java.text.Collator;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.faces.context.FacesContext;
import javax.servlet.http.*;

import lotus.domino.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import com.ibm.commons.util.io.json.*;
import com.ibm.xsp.extlib.util.ExtLibUtil;

public class ApiServiceBean {

    public void handleRequest() {

        FacesContext fc = FacesContext.getCurrentInstance();
        PrintWriter writer = null;
        HttpServletResponse response = null;

        try {
        	response = (HttpServletResponse) fc.getExternalContext().getResponse();
        	response.setContentType("application/json; charset=UTF-8");

        	// Erzwingt Revalidierung bei jedem Aufruf, statt dass der Browser
        	// die Antwort ungeprueft aus dem Cache liefert oder sie mangels
        	// Cache-Control gar nicht erst speichert (sonst kommt nie ein
        	// If-None-Match zurueck).
        	response.setHeader("Cache-Control", "no-cache, private");

        	// Laeuft das Frontend auf einer anderen Adresse (CORS), darf
        	// JavaScript nur wenige Standard-Header lesen. X-Total-Count und
        	// ETag muessen ausdruecklich freigegeben werden, sonst liefert
        	// response.headers.get() null.
        	response.setHeader("Access-Control-Expose-Headers", "X-Total-Count, ETag");

        	response.setStatus(HttpServletResponse.SC_OK);
        	writer = response.getWriter();

        	HttpServletRequest req = (HttpServletRequest) fc.getExternalContext().getRequest();
        	String uri = req.getRequestURI();
        	String endpoint = extractEndpoint(uri);

            Map<String, String> params = fc.getExternalContext().getRequestParameterMap();

            Session session = (Session) ExtLibUtil.resolveVariable("session");

            Map<String, Object> config = getConfig(session, endpoint);

            if(config == null) {
                writeError(writer, "Unknown endpoint");
                return;
            }

            // Paging/Sortierung/Filter nur, wenn einer der Parameter gesetzt
            // ist. Ohne Parameter wird das JSON unveraendert wie bisher
            // geliefert. Mit Parametern immer als {"anzahl":..,"daten":..};
            // "daten" ist bei "arr" ohne "bereich" das Objekt der Bereiche
            // (gefiltert, sortiert und geblaettert je Bereich, dazu
            // "anzahlJeBereich"), mit "bereich" und bei "obj" ein Array.
            // "auswahl=feld" liefert stattdessen die vorkommenden Werte des
            // Feldes. "filter=feld:wert1|wert2" (mehrfach moeglich) bzw.
            // "feld=x&wert=y" liefern nur die passenden Zeilen.
            String bereich = trimToNull(params.get("bereich"));
            String sort = trimToNull(params.get("sort"));
            String auswahl = trimToNull(params.get("auswahl"));

            @SuppressWarnings("unchecked")
            Map<String, String[]> paramValues = fc.getExternalContext().getRequestParameterValuesMap();
            List<FieldFilter> filters = parseFilters(paramValues.get("filter"),
                params.get("feld"), params.get("wert"), getFieldTypes(config));

            boolean paged = bereich != null || sort != null || auswahl != null || !filters.isEmpty()
                || params.containsKey("start") || params.containsKey("limit");

            int start = Math.max(0, parseInt(params.get("start"), 0));
            int limit = Math.max(0, getLimit(config, params));

            // MIME-Items roh lesen: mit ConvertMime=true (Standard) wandelt
            // Domino das Json-Item beim Oeffnen des Dokuments in Rich Text
            // und beim Lesen wieder zurueck - dabei entstehen Zeilenumbrueche
            // und verlorene Zeichen im JSON.
            boolean convertMime = session.isConvertMime();
            session.setConvertMime(false);

            Document cacheDoc = getCacheDocument(session, endpoint, config);

            try {
                // Bevorzugt: ETag kommt direkt aus dem vom ApiCacheAgent
                // vorgebauten Cache-Dokument, kein View-Zugriff noetig.
                // Fallback (kein Cache-Dokument vorhanden, z.B. neuer
                // Endpoint oder Agent noch nicht gelaufen): wie bisher live
                // per Zweitdurchlauf ermitteln.
                String baseETag = (cacheDoc != null)
                    ? cacheDoc.getItemValueString("ETag")
                    : null;

                if(baseETag == null || baseETag.isEmpty()) {
                    baseETag = generateETag(DataService.getCacheKey(session, config));
                }

                // Jede Seite/Sortierung bekommt einen eigenen ETag, abgeleitet
                // vom ETag des Gesamt-JSON - ohne die Daten anzufassen, damit
                // der 304 weiterhin vor jedem Parsen greift. RESPONSE_VERSION
                // gehoert immer dazu, siehe dort.
                String etag = null;
                if(baseETag != null) {
                    etag = paged
                        ? generateETag(baseETag + "|" + RESPONSE_VERSION + "|" + bereich + "|" + start
                            + "|" + limit + "|" + sort + "|" + auswahl + "|" + filterKey(filters))
                        : generateETag(baseETag + "|" + RESPONSE_VERSION);
                }

                if(etag != null) {
                    response.setHeader("ETag", etag);
                }

                String ifNoneMatch = req.getHeader("If-None-Match");

                if(etag != null && matchesETag(ifNoneMatch, etag)) {
                    response.setStatus(HttpServletResponse.SC_NOT_MODIFIED);
                    return;
                }

                if(!paged) {
                    writer.write(loadJson(session, config, cacheDoc));
                    return;
                }

                ParsedData data = getParsedData(session, endpoint, baseETag, config, cacheDoc);

                if(auswahl != null) {
                    // Werte fuer eine Auswahlliste, ein gesetzter Filter wirkt
                    // mit (fuer abhaengige Auswahllisten). Bei "arr" ohne
                    // "bereich" je Bereich, sonst als ein Array.
                    if(bereich == null && "arr".equals(config.get("art"))) {
                        writer.write(distinctGroups(data.groups, filters, auswahl, config));
                    } else {
                        writer.write(distinctValues(filterRows(data.select(bereich), filters), auswahl, config).toString());
                    }
                    return;
                }

                if(bereich == null && "arr".equals(config.get("art"))) {
                    // X-Total-Count = alle (gefilterten) Zeilen ueber alle Bereiche
                    int total = filterRows(data.all, filters).length();
                    response.setHeader("X-Total-Count", String.valueOf(total));

                    // Gesamtzahl immer auch im JSON: X-Total-Count kann
                    // JavaScript nicht lesen, wenn der Server die CORS-Freigabe
                    // Access-Control-Expose-Headers ueberschreibt.
                    writer.write("{\"anzahl\":" + total
                        + ",\"anzahlJeBereich\":" + groupCounts(data.groups, filters)
                        + ",\"daten\":" + pageGroups(data.groups, filters, sort, config, start, limit) + "}");
                    return;
                }

                List<Object> sorted = sortRows(filterRows(data.select(bereich), filters), sort, config);

                response.setHeader("X-Total-Count", String.valueOf(sorted.size()));

                // Gesamtzahl immer auch im JSON, siehe oben
                writer.write("{\"anzahl\":" + sorted.size()
                    + ",\"daten\":" + pageOf(sorted, start, limit).toString() + "}");

            } finally {
                if(cacheDoc != null) {
                    cacheDoc.recycle();
                }
                session.setConvertMime(convertMime);
            }

        } catch (Exception e) {
           StringWriter sw = new StringWriter();
           e.printStackTrace(new PrintWriter(sw));
           writeError(response, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, sw.toString());
        } finally {
            // Auf jedem Weg, auch nach den return-Anweisungen oben (304,
            // unbekannter Endpoint, Ausgabe ohne Parameter): sonst rendert
            // JSF danach die XPage selbst und haengt ihr HTML an das JSON an.
            fc.responseComplete();
        }
    }

    private String extractEndpoint(String uri) {

        int idx = uri.indexOf(".xsp/");
        if(idx == -1) {
            return "default";
        }

        String part = uri.substring(idx + 5);

        if(part.contains("/")) {
            part = part.substring(0, part.indexOf("/"));
        }

        return part.toLowerCase();
    }

    // -------- CACHE DOCUMENT (ApiCacheAgent) --------

    private static final String DEFAULT_CACHE_VIEW = "vwApiCache";

    /**
     * Teil jedes ETags. Hochzaehlen, wenn sich Format oder Header der
     * Antwort aendern, ohne dass sich die Daten aendern: Sonst antwortet die
     * API den Browsern mit 304, und die nehmen weiter ihre alte, gespeicherte
     * Antwort samt alten Headern. Mit neuer Version passt kein alter ETag
     * mehr, jeder Browser laedt einmal neu.
     * 2 = Access-Control-Expose-Headers eingefuehrt.
     * 3 = Antworten mit Parametern immer als {"anzahl":..,"daten":..}.
     * 4-6 = andere Varianten der Anzahl, wieder verworfen.
     * 7 = wieder wie 3: {"anzahl":..,"daten":..}.
     */
    private static final String RESPONSE_VERSION = "7";

    /**
     * Sucht das vom ApiCacheAgent vorgebaute Cache-Dokument fuer den
     * Endpoint ueber die im Config-JSON hinterlegte View (Schluessel
     * "cacheView", faellt auf DEFAULT_CACHE_VIEW zurueck, falls der
     * Schluessel in einer Config fehlt). Selektion dort Form="ApiCache",
     * sortiert nach Endpoint. Existiert die View oder das Dokument (noch)
     * nicht, wird null zurueckgegeben und handleRequest() faellt auf die
     * alte Live-Berechnung zurueck - kein Fehler.
     */
    private Document getCacheDocument(Session session, String endpoint, Map<String, Object> config) {
        try {
            Database db = session.getCurrentDatabase();

            String cacheViewName = (String) config.get("cacheView");
            if(cacheViewName == null || cacheViewName.trim().isEmpty()) {
                cacheViewName = DEFAULT_CACHE_VIEW;
            }

            View cacheView = db.getView(cacheViewName);

            if(cacheView == null) {
                return null;
            }

            cacheView.setAutoUpdate(false);
            Document doc = cacheView.getDocumentByKey(endpoint, true);
            cacheView.recycle();

            return doc;

        } catch(Exception e) {
            return null;
        }
    }

    private String readCachedJson(Document cacheDoc) {
        try {
            MIMEEntity body = cacheDoc.getMIMEEntity("Json");

            if(body == null) {
                return null;
            }

            // Der Agent legt das JSON Base64-kodiert ab (siehe
            // ApiCacheAgent.writeJson). decodeContent() aendert nur die Kopie
            // im Speicher, das Dokument wird hier nicht gespeichert. Aeltere,
            // unkodierte Cache-Dokumente werden unveraendert gelesen.
            if(body.getEncoding() != MIMEEntity.ENC_NONE) {
                body.decodeContent();
            }

            return body.getContentAsText();

        } catch(Exception e) {
            e.printStackTrace();
            return null;
        }
    }

    /**
     * Gesamt-JSON des Endpoints: aus dem Cache-Dokument, sonst live gebaut.
     */
    private String loadJson(Session session, Map<String, Object> config, Document cacheDoc) throws Exception {
        String json = (cacheDoc != null) ? readCachedJson(cacheDoc) : null;

        if(json == null) {
            // Kein (nutzbares) Cache-Dokument -> wie bisher live aufbauen
            json = DataService.getData(session, config);
        }

        return json;
    }

    // -------- PAGING / SORTIERUNG --------

    private static final String PARSED_SCOPE_PREFIX = "apiRest.parsed.";

    /**
     * Geparstes Gesamt-JSON eines Endpoints. Wird nach dem Aufbau nicht mehr
     * veraendert und kann deshalb von parallelen Requests gelesen werden.
     */
    private static final class ParsedData {
        final String etag;
        final JSONArray all;
        final Map<String, JSONArray> groups;

        ParsedData(String etag, JSONArray all, Map<String, JSONArray> groups) {
            this.etag = etag;
            this.all = all;
            this.groups = groups;
        }

        /**
         * Ohne Bereich alle Zeilen (bei "both" die "obj"-Liste), mit Bereich
         * nur dessen Zeilen. Bei "obj" gibt es keine Bereiche, der Parameter
         * wird dort ignoriert.
         */
        JSONArray select(String bereich) {
            if(bereich == null || groups == null) {
                return all;
            }
            JSONArray rows = groups.get(bereich);
            return (rows != null) ? rows : new JSONArray();
        }
    }

    /**
     * Haelt das geparste JSON pro Endpoint im applicationScope, damit nicht
     * jeder Seitenaufruf die komplette Datenmenge neu parst. Aendert sich der
     * ETag (Agent hat neu gebaut), wird der alte Eintrag ersetzt.
     */
    private ParsedData getParsedData(Session session, String endpoint, String etag,
            Map<String, Object> config, Document cacheDoc) throws Exception {

        Map<String, Object> appScope = ExtLibUtil.getApplicationScope();
        String key = PARSED_SCOPE_PREFIX + endpoint;

        Object memo = appScope.get(key);
        if(etag != null && memo instanceof ParsedData && etag.equals(((ParsedData) memo).etag)) {
            return (ParsedData) memo;
        }

        String json = loadJson(session, config, cacheDoc);
        String jsonType = (String) config.get("art");

        ParsedData data;

        if("arr".equals(jsonType)) {
            Map<String, JSONArray> groups = parseGroups(json);
            JSONArray all = new JSONArray();
            for(JSONArray rows : groups.values()) {
                for(int i = 0; i < rows.length(); i++) {
                    all.put(rows.get(i));
                }
            }
            data = new ParsedData(etag, all, groups);

        } else if("both".equals(jsonType)) {
            JSONObject both = new JSONObject(json);
            JSONObject grouped = both.getJSONObject("arr");
            Map<String, JSONArray> groups = new LinkedHashMap<String, JSONArray>();
            Iterator<?> keys = grouped.keys();
            while(keys.hasNext()) {
                String k = (String) keys.next();
                groups.put(k, grouped.getJSONArray(k));
            }
            data = new ParsedData(etag, both.getJSONArray("obj"), groups);

        } else {
            data = new ParsedData(etag, new JSONArray(json), null);
        }

        if(etag != null) {
            appScope.put(key, data);
        }

        return data;
    }

    /**
     * Liest das gruppierte "arr"-Objekt so ein, dass die Reihenfolge der
     * Bereiche erhalten bleibt (new JSONObject(json) wuerde sie verlieren).
     */
    private Map<String, JSONArray> parseGroups(String json) throws Exception {
        JSONTokener x = new JSONTokener(json);
        Map<String, JSONArray> groups = new LinkedHashMap<String, JSONArray>();

        if(x.nextClean() != '{') {
            throw x.syntaxError("A JSONObject text must begin with '{'");
        }

        while(true) {
            char c = x.nextClean();
            if(c == '}') {
                return groups;
            }
            if(c == 0) {
                throw x.syntaxError("A JSONObject text must end with '}'");
            }
            x.back();

            String key = x.nextValue().toString();

            if(x.nextClean() != ':') {
                throw x.syntaxError("Expected a ':' after a key");
            }

            Object value = x.nextValue();
            groups.put(key, (value instanceof JSONArray) ? (JSONArray) value : new JSONArray());

            c = x.nextClean();
            if(c == '}') {
                return groups;
            }
            if(c != ',') {
                throw x.syntaxError("Expected a ',' or '}'");
            }
        }
    }

    /**
     * Filtert, sortiert und blaettert jeden Bereich fuer sich und schreibt sie als
     * Objekt {"Kap1":[...],"Kap2":[...]} in View-Reihenfolge (ein
     * JSONObject wuerde die Reihenfolge verlieren). Bereiche, deren Seite
     * leer ist, bleiben mit [] enthalten.
     */
    private String pageGroups(Map<String, JSONArray> groups, List<FieldFilter> filters, String sort,
            Map<String, Object> config, int start, int limit) throws Exception {

        StringBuilder out = new StringBuilder("{");

        for(Map.Entry<String, JSONArray> e : groups.entrySet()) {
            if(out.length() > 1) {
                out.append(',');
            }
            List<Object> sorted = sortRows(filterRows(e.getValue(), filters), sort, config);
            out.append(JSONObject.quote(e.getKey())).append(':')
               .append(pageOf(sorted, start, limit).toString());
        }

        return out.append('}').toString();
    }

    /**
     * Anzahl der (gefilterten) Zeilen je Bereich, als Objekt
     * {"Kap1":3,"Kap2":0} in View-Reihenfolge.
     */
    private String groupCounts(Map<String, JSONArray> groups, List<FieldFilter> filters) {
        StringBuilder out = new StringBuilder("{");

        for(Map.Entry<String, JSONArray> e : groups.entrySet()) {
            if(out.length() > 1) {
                out.append(',');
            }
            out.append(JSONObject.quote(e.getKey())).append(':')
               .append(filterRows(e.getValue(), filters).length());
        }

        return out.append('}').toString();
    }

    private JSONArray pageOf(List<Object> rows, int start, int limit) {
        int total = rows.size();
        int from = Math.min(start, total);
        int to = (int) Math.min((long) from + limit, total);

        JSONArray page = new JSONArray();
        for(int i = from; i < to; i++) {
            page.put(rows.get(i));
        }
        return page;
    }

    /**
     * Sortiert nach "sort=feld,-feld2" (Minus = absteigend). Erlaubt sind die
     * json-Namen aus "fields", eingeschraenkt durch die optionale Liste
     * "sortable" in der Config; unbekannte Felder werden ignoriert. Zahlen
     * und Booleans werden als solche verglichen, alles andere als Text
     * (deutsch, ohne Gross-/Kleinschreibung). Leere Werte stehen immer am
     * Ende, bei Gleichstand bleibt die View-Reihenfolge.
     */
    private List<Object> sortRows(JSONArray rows, String sort, Map<String, Object> config) throws Exception {

        List<Object> list = new ArrayList<Object>(rows.length());
        for(int i = 0; i < rows.length(); i++) {
            list.add(rows.get(i));
        }

        if(sort == null) {
            return list;
        }

        Set<String> allowed = getSortableFields(config);
        final List<String> keys = new ArrayList<String>();
        final List<Boolean> descending = new ArrayList<Boolean>();

        for(String part : sort.split(",")) {
            String p = part.trim();
            boolean desc = p.startsWith("-");
            if(desc || p.startsWith("+")) {
                p = p.substring(1).trim();
            }
            if(allowed.contains(p)) {
                keys.add(p);
                descending.add(desc);
            }
        }

        if(keys.isEmpty()) {
            return list;
        }

        final Collator collator = Collator.getInstance(Locale.GERMAN);
        collator.setStrength(Collator.SECONDARY);

        Collections.sort(list, new Comparator<Object>() {
            public int compare(Object a, Object b) {
                for(int i = 0; i < keys.size(); i++) {
                    Object va = (a instanceof JSONObject) ? ((JSONObject) a).opt(keys.get(i)) : null;
                    Object vb = (b instanceof JSONObject) ? ((JSONObject) b).opt(keys.get(i)) : null;

                    boolean na = isEmpty(va);
                    boolean nb = isEmpty(vb);
                    if(na || nb) {
                        if(na && nb) {
                            continue;
                        }
                        return na ? 1 : -1;
                    }

                    int r = compareValues(va, vb, collator);
                    if(r != 0) {
                        return descending.get(i) ? -r : r;
                    }
                }
                return 0;
            }
        });

        return list;
    }

    /**
     * Ein Filter: Feld und erlaubte Werte. Eine Zeile passt, wenn ihr Feld
     * einen der Werte hat (ODER). Ein Wert kann mit >=, <=, > oder <
     * beginnen, siehe matches().
     */
    private static final class FieldFilter {
        final String field;
        final List<String> values;
        final boolean unixdate;

        FieldFilter(String field, List<String> values, boolean unixdate) {
            this.field = field;
            this.values = values;
            this.unixdate = unixdate;
        }
    }

    /**
     * Liest "filter=feld:wert1|wert2" (beliebig oft) und das einfache
     * "feld=x&wert=y". Feldname bis zum ersten ":", "=", "<" oder ">" -
     * "datum>=25.03.2025" und "kategorie=News" gehen also auch ohne ":".
     * Werte durch "|" getrennt (bei "wert" wird nicht getrennt). Filter mit
     * unbekanntem Feld oder ohne Wert werden ignoriert, wie unbekannte
     * Sortierfelder.
     */
    private List<FieldFilter> parseFilters(String[] filterParams, String feld, String wert,
            Map<String, String> fieldTypes) {

        Set<String> fieldNames = fieldTypes.keySet();

        List<FieldFilter> filters = new ArrayList<FieldFilter>();

        if(filterParams != null) {
            for(String param : filterParams) {
                if(param == null) {
                    continue;
                }
                int sep = 0;
                while(sep < param.length() && ":=<>".indexOf(param.charAt(sep)) < 0) {
                    sep++;
                }
                if(sep == 0 || sep == param.length()) {
                    continue;
                }
                String field = param.substring(0, sep).trim();

                // ":" und "=" trennen nur, "<"/">" gehoeren zum Vergleich
                char c = param.charAt(sep);
                String rest = (c == ':' || c == '=') ? param.substring(sep + 1) : param.substring(sep);

                List<String> values = new ArrayList<String>();
                for(String v : rest.split("\\|")) {
                    String value = trimToNull(v);
                    // leere Werte und ein Operator ohne Wert ("datum>=") zaehlen nicht
                    if(value != null && trimToNull(value.replaceFirst("^(>=|<=|>|<)", "")) != null) {
                        values.add(value);
                    }
                }
                if(fieldNames.contains(field) && !values.isEmpty()) {
                    filters.add(new FieldFilter(field, values, "unixdate".equals(fieldTypes.get(field))));
                }
            }
        }

        feld = trimToNull(feld);
        wert = trimToNull(wert);
        if(feld != null && wert != null && fieldNames.contains(feld)) {
            filters.add(new FieldFilter(feld, Collections.singletonList(wert),
                "unixdate".equals(fieldTypes.get(feld))));
        }

        return filters;
    }

    /**
     * Filter als Text fuer den ETag, unabhaengig von der Reihenfolge in der
     * URL und von Gross-/Kleinschreibung der Werte.
     */
    private String filterKey(List<FieldFilter> filters) {
        List<String> parts = new ArrayList<String>();
        for(FieldFilter f : filters) {
            List<String> values = new ArrayList<String>();
            for(String v : f.values) {
                values.add(v.toLowerCase());
            }
            Collections.sort(values);
            parts.add(f.field + "=" + values);
        }
        Collections.sort(parts);
        return parts.toString();
    }

    /**
     * Nur Zeilen, die alle Filter erfuellen (UND); innerhalb eines Filters
     * reicht einer der Werte (ODER). Vergleich ohne Gross-/Kleinschreibung,
     * bei mehrwertigen Feldern reicht ein passender Einzelwert. Ohne Filter
     * wird rows unveraendert zurueckgegeben.
     */
    private JSONArray filterRows(JSONArray rows, List<FieldFilter> filters) {
        if(filters.isEmpty()) {
            return rows;
        }

        JSONArray out = new JSONArray();
        for(int i = 0; i < rows.length(); i++) {
            Object row = rows.opt(i);
            if(row instanceof JSONObject && matchesAll((JSONObject) row, filters)) {
                out.put(row);
            }
        }
        return out;
    }

    private static boolean matchesAll(JSONObject row, List<FieldFilter> filters) {
        for(FieldFilter f : filters) {
            Object value = row.opt(f.field);
            boolean any = false;
            for(String wert : f.values) {
                if(matches(value, wert, f.unixdate)) {
                    any = true;
                    break;
                }
            }
            if(!any) {
                return false;
            }
        }
        return true;
    }

    private static final String[] OPERATORS = {">=", "<=", ">", "<"};

    /**
     * Prueft einen Feldwert gegen einen Filterwert.
     *
     * Ohne Operator: gleicher Text (ohne Gross-/Kleinschreibung). Ist der
     * Filterwert ein Datum ohne Uhrzeit, passt bei Datumswerten auch jeder
     * Zeitpunkt an diesem Tag.
     *
     * Mit >=, <=, > oder < davor: Vergleich als Datum (siehe parseDate),
     * sonst als Zahl. Bei einem Datum ohne Uhrzeit zaehlt der ganze Tag:
     * ">=25.03.2025" ab 25.03. 00:00, "<=31.12.2025" bis einschliesslich
     * 31.12., ">25.03.2025" ab 26.03., "<25.03.2025" bis 24.03.
     * Werte, die sich nicht als Datum bzw. Zahl lesen lassen, passen nicht.
     *
     * unixdate: das Feld hat type "unixdate", Zahlen sind dann Sekunden
     * seit 1970.
     */
    private static boolean matches(Object value, String wert, boolean unixdate) {
        if(value instanceof JSONArray) {
            JSONArray values = (JSONArray) value;
            for(int i = 0; i < values.length(); i++) {
                if(matches(values.opt(i), wert, unixdate)) {
                    return true;
                }
            }
            return false;
        }

        String op = null;
        for(String o : OPERATORS) {
            if(wert.startsWith(o)) {
                op = o;
                break;
            }
        }

        if(op == null) {
            String text = valueText(value);
            if(text != null && text.equalsIgnoreCase(wert)) {
                return true;
            }

            ParsedDate day = parseDate(wert);
            if(day != null && day.dateOnly) {
                LocalDateTime v = valueDate(value, unixdate);
                return v != null && !v.isBefore(day.time) && v.isBefore(day.time.plusDays(1));
            }
            return false;
        }

        String operand = wert.substring(op.length()).trim();

        ParsedDate d = parseDate(operand);
        if(d != null) {
            LocalDateTime v = valueDate(value, unixdate);
            if(v == null) {
                return false;
            }
            if(">=".equals(op)) {
                return !v.isBefore(d.time);
            }
            if(">".equals(op)) {
                return d.dateOnly ? !v.isBefore(d.time.plusDays(1)) : v.isAfter(d.time);
            }
            if("<=".equals(op)) {
                return d.dateOnly ? v.isBefore(d.time.plusDays(1)) : !v.isAfter(d.time);
            }
            return v.isBefore(d.time);
        }

        Double n = parseNumber(operand);
        Double v = (value instanceof Number) ? Double.valueOf(((Number) value).doubleValue()) : parseNumber(valueText(value));
        if(n == null || v == null) {
            return false;
        }
        int c = Double.compare(v.doubleValue(), n.doubleValue());
        if(">=".equals(op)) {
            return c >= 0;
        }
        if(">".equals(op)) {
            return c > 0;
        }
        if("<=".equals(op)) {
            return c <= 0;
        }
        return c < 0;
    }

    private static Double parseNumber(String text) {
        if(text == null) {
            return null;
        }
        try {
            return Double.valueOf(text.trim().replace(',', '.'));
        } catch(NumberFormatException e) {
            return null;
        }
    }

    /**
     * Datum eines Feldwerts in der Zeitzone des Servers: Sekunden seit 1970
     * bei "unixdate", sonst ein Text, den parseDate() lesen kann (z.B. die
     * GMT-Zeit bei type "date"). null, wenn der Wert kein Datum ist.
     */
    private static LocalDateTime valueDate(Object value, boolean unixdate) {
        if(value instanceof Number) {
            if(!unixdate) {
                return null;
            }
            return Instant.ofEpochSecond(((Number) value).longValue())
                .atZone(ZoneId.systemDefault()).toLocalDateTime();
        }
        ParsedDate d = parseDate(valueText(value));
        return (d != null) ? d.time : null;
    }

    private static final class ParsedDate {
        final LocalDateTime time;
        final boolean dateOnly;

        ParsedDate(LocalDateTime time, boolean dateOnly) {
            this.time = time;
            this.dateOnly = dateOnly;
        }
    }

    // TT.MM.JJJJ [HH:MM[:SS]], JJJJ-MM-TT[THH:MM[:SS]], MM/TT/JJJJ [HH:MM[:SS] [AM|PM]];
    // danach optional GMT, UTC, Z oder +01:00 (dann wird in Serverzeit umgerechnet).
    private static final Pattern DATE_DE = Pattern.compile(
        "(\\d{1,2})\\.(\\d{1,2})\\.(\\d{4}|\\d{2})(?:[ T,]+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?)?(.*)");
    private static final Pattern DATE_ISO = Pattern.compile(
        "(\\d{4})-(\\d{1,2})-(\\d{1,2})(?:[ T](\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?:\\.\\d+)?)?(.*)");
    private static final Pattern DATE_US = Pattern.compile(
        "(\\d{1,2})/(\\d{1,2})/(\\d{4}|\\d{2})(?:[ T,]+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\s*(AM|PM)?)?(.*)",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern ZONE = Pattern.compile("\\s*(GMT|UTC|Z|[+-]\\d{2}:?\\d{2})?\\s*",
        Pattern.CASE_INSENSITIVE);

    /**
     * Liest ein Datum mit optionaler Uhrzeit. Zweistellige Jahre zaehlen
     * als 20xx. Mit Zeitzone (GMT/UTC/Z/+hh:mm) wird in die Zeitzone des
     * Servers umgerechnet, ohne gilt die Zeit als Serverzeit. null, wenn der
     * Text kein solches Datum ist.
     */
    private static ParsedDate parseDate(String text) {
        if(text == null) {
            return null;
        }
        text = text.trim();

        try {
            Matcher m = DATE_DE.matcher(text);
            if(m.matches()) {
                return toParsedDate(year(m.group(3)), m.group(2), m.group(1),
                    m.group(4), m.group(5), m.group(6), null, m.group(7));
            }
            m = DATE_ISO.matcher(text);
            if(m.matches()) {
                return toParsedDate(Integer.parseInt(m.group(1)), m.group(2), m.group(3),
                    m.group(4), m.group(5), m.group(6), null, m.group(7));
            }
            m = DATE_US.matcher(text);
            if(m.matches()) {
                return toParsedDate(year(m.group(3)), m.group(1), m.group(2),
                    m.group(4), m.group(5), m.group(6), m.group(7), m.group(8));
            }
        } catch(DateTimeException e) {
            // z.B. 31.02.2025
        }
        return null;
    }

    private static int year(String y) {
        int year = Integer.parseInt(y);
        return (y.length() == 2) ? 2000 + year : year;
    }

    private static ParsedDate toParsedDate(int year, String month, String day, String hour,
            String minute, String second, String ampm, String rest) {

        Matcher zone = ZONE.matcher(rest != null ? rest : "");
        if(!zone.matches()) {
            return null;
        }

        int h = (hour != null) ? Integer.parseInt(hour) : 0;
        if(ampm != null) {
            h = (h % 12) + ("PM".equalsIgnoreCase(ampm) ? 12 : 0);
        }

        LocalDateTime time = LocalDateTime.of(year, Integer.parseInt(month), Integer.parseInt(day), h,
            (minute != null) ? Integer.parseInt(minute) : 0,
            (second != null) ? Integer.parseInt(second) : 0);

        String z = zone.group(1);
        if(z != null) {
            ZoneOffset offset = ("GMT".equalsIgnoreCase(z) || "UTC".equalsIgnoreCase(z) || "Z".equalsIgnoreCase(z))
                ? ZoneOffset.UTC
                : ZoneOffset.of(z.length() == 5 ? z.substring(0, 3) + ":" + z.substring(3) : z);
            time = time.atOffset(offset).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
        }

        return new ParsedDate(time, hour == null);
    }

    /**
     * Alle vorkommenden Werte des Feldes fuer eine Auswahlliste: ohne leere
     * Werte, ohne Doppelte (ohne Gross-/Kleinschreibung), sortiert wie bei
     * "sort". Mehrwertige Felder liefern jeden Einzelwert. Unbekanntes Feld
     * ergibt [].
     */
    private JSONArray distinctValues(JSONArray rows, String feld, Map<String, Object> config) {
        JSONArray out = new JSONArray();

        if(!getFieldNames(config).contains(feld)) {
            return out;
        }

        Map<String, Object> seen = new LinkedHashMap<String, Object>();
        for(int i = 0; i < rows.length(); i++) {
            Object row = rows.opt(i);
            if(row instanceof JSONObject) {
                collectValues(((JSONObject) row).opt(feld), seen);
            }
        }

        List<Object> values = new ArrayList<Object>(seen.values());

        final Collator collator = Collator.getInstance(Locale.GERMAN);
        collator.setStrength(Collator.SECONDARY);

        Collections.sort(values, new Comparator<Object>() {
            public int compare(Object a, Object b) {
                return compareValues(a, b, collator);
            }
        });

        for(Object v : values) {
            out.put(v);
        }
        return out;
    }

    /**
     * distinctValues() je Bereich, als Objekt {"Kap1":[...],"Kap2":[...]} in
     * View-Reihenfolge. Bereiche ohne Werte bleiben mit [] enthalten.
     */
    private String distinctGroups(Map<String, JSONArray> groups, List<FieldFilter> filters,
            String auswahl, Map<String, Object> config) {

        StringBuilder out = new StringBuilder("{");

        for(Map.Entry<String, JSONArray> e : groups.entrySet()) {
            if(out.length() > 1) {
                out.append(',');
            }
            out.append(JSONObject.quote(e.getKey())).append(':')
               .append(distinctValues(filterRows(e.getValue(), filters), auswahl, config).toString());
        }

        return out.append('}').toString();
    }

    private static void collectValues(Object value, Map<String, Object> seen) {
        if(value instanceof JSONArray) {
            JSONArray values = (JSONArray) value;
            for(int i = 0; i < values.length(); i++) {
                collectValues(values.opt(i), seen);
            }
            return;
        }

        String text = valueText(value);
        if(text != null && !seen.containsKey(text.toLowerCase())) {
            seen.put(text.toLowerCase(), value);
        }
    }

    /**
     * Vergleichbarer Text eines einfachen Wertes, null fuer leere Werte und
     * Objekte/Arrays. Zahlen wie im JSON (2.0 -> "2"), damit ein Wert aus
     * der Auswahlliste unveraendert als "wert" zurueckgegeben werden kann.
     */
    private static String valueText(Object value) {
        if(isEmpty(value) || value instanceof JSONObject || value instanceof JSONArray) {
            return null;
        }
        if(value instanceof Number) {
            try {
                return JSONObject.numberToString((Number) value);
            } catch(Exception e) {
                return value.toString();
            }
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * Die json-Namen aus "fields" der Config mit ihrem "type" (klein
     * geschrieben, "string" wenn keiner angegeben ist).
     */
    private Map<String, String> getFieldTypes(Map<String, Object> config) {
        Map<String, String> types = new LinkedHashMap<String, String>();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fields = (List<Map<String, Object>>) config.get("fields");
        if(fields != null) {
            for(Map<String, Object> f : fields) {
                Object json = f.get("json");
                if(json != null) {
                    Object type = f.get("type");
                    types.put(json.toString(), (type != null) ? type.toString().trim().toLowerCase() : "string");
                }
            }
        }

        return types;
    }

    /**
     * Die json-Namen aus "fields" der Config.
     */
    private Set<String> getFieldNames(Map<String, Object> config) {
        Set<String> fieldNames = new HashSet<String>();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fields = (List<Map<String, Object>>) config.get("fields");
        if(fields != null) {
            for(Map<String, Object> f : fields) {
                Object json = f.get("json");
                if(json != null) {
                    fieldNames.add(json.toString());
                }
            }
        }

        return fieldNames;
    }

    private Set<String> getSortableFields(Map<String, Object> config) {
        Set<String> fieldNames = getFieldNames(config);

        Object sortable = config.get("sortable");
        if(sortable instanceof List) {
            Set<String> allowed = new HashSet<String>();
            for(Object s : (List<?>) sortable) {
                if(s != null && fieldNames.contains(s.toString())) {
                    allowed.add(s.toString());
                }
            }
            return allowed;
        }

        return fieldNames;
    }

    private static boolean isEmpty(Object value) {
        return value == null || value == JSONObject.NULL || "".equals(value);
    }

    private static int compareValues(Object a, Object b, Collator collator) {
        if(a instanceof Number && b instanceof Number) {
            return Double.compare(((Number) a).doubleValue(), ((Number) b).doubleValue());
        }
        if(a instanceof Boolean && b instanceof Boolean) {
            return ((Boolean) a).compareTo((Boolean) b);
        }
        return collator.compare(a.toString(), b.toString());
    }

    private int getLimit(Map<String, Object> config, Map<String, String> params) {

        int def = 5000;
        int max = 20000;

        if(config.containsKey("limit")) {
            Map limitCfg = (Map) config.get("limit");
            def = ((Number) limitCfg.get("default")).intValue();
            max = ((Number) limitCfg.get("max")).intValue();
        }

        int req = parseInt(params.get("limit"), def);
        return Math.min(req, max);
    }

    private int parseInt(String val, int def) {
        try {
            return val != null ? Integer.parseInt(val.trim()) : def;
        } catch(Exception e) {
            return def;
        }
    }

    private String trimToNull(String val) {
        if(val == null || val.trim().isEmpty()) {
            return null;
        }
        return val.trim();
    }

    // -------- ETAG HANDLING --------

    /**
     * Berechnet einen starken ETag als MD5-Hash des JSON-Inhalts.
     * Aendert sich der Inhalt nicht, bleibt der ETag identisch.
     */
    private String generateETag(String content) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] hash = md.digest(content.getBytes("UTF-8"));

            StringBuilder hex = new StringBuilder(hash.length * 2 + 2);
            for(byte b : hash) {
                hex.append(String.format("%02x", b));
            }

            return "\"" + hex.toString() + "\"";

        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Prueft den If-None-Match Header gegen den aktuellen ETag.
     * Unterstuetzt "*", einzelne sowie kommaseparierte Listen von ETags
     * und optionale schwache (W/) Praefixe.
     */
    private boolean matchesETag(String ifNoneMatch, String currentETag) {

        if(ifNoneMatch == null || ifNoneMatch.trim().isEmpty()) {
            return false;
        }

        if("*".equals(ifNoneMatch.trim())) {
            return true;
        }

        for(String candidate : ifNoneMatch.split(",")) {
            String c = candidate.trim();

            if(c.startsWith("W/") || c.startsWith("w/")) {
                c = c.substring(2);
            }

            if(c.equals(currentETag)) {
                return true;
            }
        }

        return false;
    }

    private void writeError(PrintWriter writer, String msg) {
        try {
            JSONObject err = new JSONObject();
            err.put("error", msg);
            writer.write(err.toString());
        } catch(Exception ignore) {}
    }

    private void writeError(HttpServletResponse response, int status, String message) {

        try {
            if(response == null) return;

            response.setStatus(status);
            response.setContentType("application/json; charset=UTF-8");

            JSONObject err = new JSONObject();

            // 👉 HIER passiert die Magie
            JSONArray arr = new JSONArray();

            if(message != null) {
                String[] lines = message.split("\\r?\\n");

                for(String line : lines) {
                    arr.put(line);
                }
            }

            err.put("error", arr);

            PrintWriter writer = response.getWriter();
            writer.write(err.toString());

        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    // -------- CONFIG LOADING --------

    private Map<String, Object> getConfig(Session session, String key) throws Exception {

        Database db = session.getCurrentDatabase();

        View view = db.getView("vwVariableAll");
        Document doc = view.getDocumentByKey(key, true);

        if(doc == null) {
            return null;
        }

        String json = doc.getItemValueString("ConfigJson");

        @SuppressWarnings("unchecked")
        Map<String, Object> config =
            (Map<String, Object>) JsonParser.fromJson(
                JsonJavaFactory.instanceEx, json
            );

        doc.recycle();
        view.recycle();
        db.recycle();

        return config;
    }
}
