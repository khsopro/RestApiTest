package apiRest;

import java.security.MessageDigest;
import java.text.ParseException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Vector;

import lotus.domino.*;

import com.ibm.icu.text.SimpleDateFormat;
import com.ibm.commons.util.io.json.*;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Scheduled Agent: baut das JSON der in vwVariableAll definierten Endpoints
 * vor (getData() unten, gleiche Logik wie DataService.getData() unter
 * Code/Java) und legt es zusammen mit dem passenden ETag in einem
 * Cache-Dokument ab.
 *
 * Laeuft nur auf dem Server aus Profildokument "ApiCacheConfig", Feld
 * "AgentServer". Pro Zeitplan-Lauf werden zuerst die offenen
 * Request-Dokumente (Form "ApiCacheRequest", View vwApiCacheRequests)
 * nacheinander abgearbeitet. Kam seit "UpdateInterval" (Feld in
 * "ApiCacheConfig", Millisekunden, Standard 30 Minuten) kein Request,
 * werden alle Endpoints neu
 * gebaut, hoechstens in diesem Abstand. Die Zeitstempel dafuer
 * liegen im Profildokument "ApiCacheState". Erledigte Requests werden nach
 * "RequestRetention" (Feld in "ApiCacheConfig", Millisekunden, Standard 24
 * Stunden) geloescht.
 *
 * Java-Agents in dieser Domino-Umgebung akzeptieren nur genau eine
 * kompilierte Klasse - weder eine zweite Top-Level-Klasse in derselben Datei
 * noch eine statische verschachtelte Klasse funktionierten (erstere gab zur
 * Laufzeit "NotesContext not initialized for the thread", letztere bereits
 * einen Kompilierfehler). Deshalb ist die Bau-Logik hier direkt als private
 * Methoden auf ApiCacheAgent dupliziert statt die geteilte DataService
 * (Code/Java, von ApiServiceBean genutzt) zu referenzieren. Aendert sich die
 * Feldkonvertierung/JSON-Struktur, muss das an beiden Stellen gepflegt
 * werden.
 */
public class ApiCacheAgent extends AgentBase {

    private static final String CACHE_FORM = "ApiCache";

    /**
     * Speicherformat der Cache-Dokumente. Ein Dokument mit unveraendertem
     * ETag wird nur dann nicht neu geschrieben, wenn es schon in diesem
     * Format vorliegt. Hochzaehlen, wenn sich die Art der Speicherung
     * aendert (z.B. Kodierung), damit alte Dokumente einmal neu geschrieben
     * werden.
     * 2 = Base64-MIME, alte MIME-Teile und $FILE-Anhaenge entfernt.
     */
    private static final String CACHE_FORMAT = "2";
    private static final String CONFIG_VIEW = "vwVariableAll";
    private static final String DEFAULT_CACHE_VIEW = "vwApiCache";
    private static final String AGENT_CONFIG_PROFILE = "ApiCacheConfig";
    private static final String AGENT_STATE_PROFILE = "ApiCacheState";
    private static final String QUEUE_VIEW = "vwApiCacheRequests";
    private static final String DONE_REQUESTS_VIEW = "vwApiCacheRequestsDone";
    private static final long DEFAULT_UPDATE_INTERVAL_MILLIS = 30L * 60L * 1000L;
    private static final long DEFAULT_REQUEST_RETENTION_MILLIS = 24L * 60L * 60L * 1000L;

    // -------- Zusammenfassung des Laufs --------
    // Statt vieler Einzelmeldungen schreibt der Agent am Ende eine Zeile ins
    // Log (logSummary), und nur, wenn etwas passiert ist. Exceptions werden
    // weiterhin sofort mit Stacktrace ausgegeben.

    private String runMode = null;
    private int savedCount = 0;
    private int unchangedCount = 0;
    private int requestCount = 0;
    private int deletedCount = 0;
    private int errorCount = 0;
    private final List<String> notes = new ArrayList<String>();

    /**
     * Liest ein Millisekunden-Feld aus dem Profildokument "ApiCacheConfig" -
     * als Zahl- oder Textfeld. Fehlt es oder ist es ungueltig (nicht
     * positiv), gilt defaultMillis.
     */
    private long getConfigMillis(Database db, String field, long defaultMillis) {
        long millis = 0;

        try {
            Document profileDoc = db.getProfileDocument(AGENT_CONFIG_PROFILE, "");

            if(profileDoc != null) {
                millis = (long) profileDoc.getItemValueDouble(field);

                if(millis <= 0) {
                    String text = profileDoc.getItemValueString(field);
                    if(text != null && !text.trim().isEmpty()) {
                        millis = Long.parseLong(text.trim());
                    }
                }

                profileDoc.recycle();
            }
        } catch(Exception e) {
            millis = 0;
        }

        if(millis <= 0) {
            notes.add("kein gueltiges '" + field + "' in " + AGENT_CONFIG_PROFILE + ", Standard " + defaultMillis + " ms");
            millis = defaultMillis;
        }

        return millis;
    }

    /**
     * Liest das Feld "AgentServer" aus dem Profildokument "ApiCacheConfig".
     * Leerer Rueckgabewert = nicht konfiguriert (Agent laeuft dann nicht).
     */
    private String getConfiguredAgentServer(Database db) {
        try {
            Document profileDoc = db.getProfileDocument(AGENT_CONFIG_PROFILE, "");

            if(profileDoc == null) {
                return "";
            }

            String server = profileDoc.getItemValueString("AgentServer");
            profileDoc.recycle();

            return (server != null) ? server.trim() : "";

        } catch(Exception e) {
            return "";
        }
    }

    public void NotesMain() {

        long runStarted = System.currentTimeMillis();

        try {
            Session session = getSession();
            AgentContext agentContext = session.getAgentContext();
            Database db = agentContext.getCurrentDatabase();

            // MIME-Items roh lesen und schreiben, ohne Umwandlung in Rich
            // Text (die bricht das JSON in Zeilen um).
            session.setConvertMime(false);

            // Nur auf dem im Profildokument konfigurierten Server arbeiten.
            // Fehlt die Konfiguration (Profildokument nicht vorhanden oder
            // Feld leer), wird gar nicht gelaufen.
            String configuredServer = getConfiguredAgentServer(db);

            if(configuredServer.isEmpty()) {
                runMode = "abgebrochen";
                notes.add("kein Server im Profildokument '" + AGENT_CONFIG_PROFILE
                    + "' (Feld 'AgentServer') konfiguriert oder Profildokument nicht gefunden");
                return;
            }

            String currentServer = db.getServer();

            // Auf allen anderen Servern still beenden: der Agent laeuft
            // ("Any server") ueberall, eine Meldung wuerde dort nur das Log
            // fuellen.
            if(!configuredServer.equalsIgnoreCase(currentServer)) {
                return;
            }

            // Gezielter Aufruf per agent.RunOnServer(configDoc.NoteID): die
            // NoteID kommt als ParameterDocID an, nicht ueber
            // getDocumentContext() (das liefert bei Run/RunOnServer immer
            // null).
            Agent currentAgent = agentContext.getCurrentAgent();
            String paramDocId = (currentAgent != null) ? currentAgent.getParameterDocID() : null;

            Document contextDoc = (paramDocId != null && !paramDocId.isEmpty())
                ? db.getDocumentByID(paramDocId)
                : null;

            if(contextDoc != null) {
                String endpoint = contextDoc.getItemValueString("Titel").trim().toLowerCase();
                runMode = "Einzelaufruf '" + endpoint + "'";

                if(!endpoint.isEmpty()) {
                    try {
                        buildAndStore(session, db, endpoint, contextDoc);
                    } catch(Exception e) {
                        errorCount++;
                        System.out.println("ApiCacheAgent: Fehler bei gezieltem Aufruf fuer Endpoint '" + endpoint + "': " + e);
                        e.printStackTrace();
                    }
                } else {
                    notes.add("uebergebenes Dokument ohne 'Titel', uebersprungen");
                    contextDoc.recycle();
                }

                return;
            }

            // Zeitplan-Lauf: zuerst die Request-Queue abarbeiten. Nur wenn
            // seit "UpdateInterval" (Millisekunden) kein Request mehr kam, alle
            // Endpoints neu bauen - und auch dann hoechstens in diesem
            // Abstand.
            long now = System.currentTimeMillis();

            cleanupRequests(db, now - getConfigMillis(db, "RequestRetention", DEFAULT_REQUEST_RETENTION_MILLIS));

            Document state = db.getProfileDocument(AGENT_STATE_PROFILE, "");

            if(processQueue(session, db)) {
                state.replaceItemValue("LastRequestMillis", Double.valueOf(now));
                state.save(true, false);
                state.recycle();
                return;
            }

            long interval = getConfigMillis(db, "UpdateInterval", DEFAULT_UPDATE_INTERVAL_MILLIS);
            long lastRequest = (long) state.getItemValueDouble("LastRequestMillis");
            long lastFullRun = (long) state.getItemValueDouble("LastFullRunMillis");

            // Keine Requests, kompletter Lauf noch nicht faellig: nichts zu tun
            if(now - lastRequest < interval || now - lastFullRun < interval) {
                state.recycle();
                return;
            }

            runFullScan(session, db, state);

            state.replaceItemValue("LastFullRunMillis", Double.valueOf(now));
            state.save(true, false);
            state.recycle();

        } catch (Exception e) {
            errorCount++;
            e.printStackTrace();
        } finally {
            logSummary(runStarted);
        }
    }

    /**
     * Eine Zeile mit allem, was im Lauf passiert ist, z.B.
     * "ApiCacheAgent: Kompletter Lauf: 3 gespeichert, 27 unveraendert, 12 s".
     * Ohne Ergebnis (Leerlauf, anderer Server) keine Ausgabe.
     */
    private void logSummary(long started) {
        if(runMode == null && errorCount == 0 && deletedCount == 0) {
            return;
        }

        List<String> parts = new ArrayList<String>();
        if(requestCount > 0) {
            parts.add(requestCount + " Request(s)");
        }
        if(savedCount > 0) {
            parts.add(savedCount + " gespeichert");
        }
        if(unchangedCount > 0) {
            parts.add(unchangedCount + " unveraendert");
        }
        if(deletedCount > 0) {
            parts.add(deletedCount + " erledigte Request(s) geloescht");
        }
        if(errorCount > 0) {
            parts.add(errorCount + " Fehler");
        }
        parts.add(((System.currentTimeMillis() - started) / 1000) + " s");

        System.out.println("ApiCacheAgent: " + (runMode != null ? runMode : "Aufraeumen") + ": "
            + String.join(", ", parts)
            + (notes.isEmpty() ? "" : ". Hinweise: " + String.join("; ", notes)));
    }

    /**
     * Arbeitet alle offenen Requests (View QUEUE_VIEW, aelteste zuerst)
     * nacheinander ab. Mehrere Requests fuer dasselbe Config-Dokument werden
     * nur einmal gebaut. Jeder Request wird danach auf "done" bzw. "error"
     * gesetzt und anonymisiert ($UpdatedBy entfernt) liegen gelassen.
     *
     * @return true, wenn mindestens ein Request verarbeitet wurde
     */
    private boolean processQueue(Session session, Database db) throws Exception {

        View queueView = db.getView(QUEUE_VIEW);

        if(queueView == null) {
            notes.add("View '" + QUEUE_VIEW + "' nicht gefunden, Queue uebersprungen");
            return false;
        }

        // Erst alle UNIDs einsammeln, dann verarbeiten: ein Request mit
        // geaendertem Status faellt aus der View, das wuerde eine laufende
        // Iteration ueber die View durcheinanderbringen.
        queueView.setAutoUpdate(false);
        List<String> requestUnids = new ArrayList<String>();

        Document request = queueView.getFirstDocument();
        while(request != null) {
            requestUnids.add(request.getUniversalID());
            Document next = queueView.getNextDocument(request);
            request.recycle();
            request = next;
        }
        queueView.recycle();

        if(requestUnids.isEmpty()) {
            return false;
        }

        // ConfigUNID -> Fehlertext ("" = erfolgreich gebaut)
        Map<String, String> results = new HashMap<String, String>();

        for(String requestUnid : requestUnids) {

            Document req = db.getDocumentByUNID(requestUnid);
            String configUnid = req.getItemValueString("ConfigUNID").trim();

            if(!results.containsKey(configUnid)) {
                results.put(configUnid, buildFromConfigUnid(session, db, configUnid));
            }

            String error = results.get(configUnid);

            req.replaceItemValue("Status", error.isEmpty() ? "done" : "error");
            if(!error.isEmpty()) {
                req.replaceItemValue("ErrorText", error);
            }
            req.replaceItemValue("ProcessedAt", session.createDateTime(new Date()));
            req.removeItem("$UpdatedBy");
            req.save(true, false);
            req.recycle();
        }

        runMode = "Queue";
        requestCount += requestUnids.size();

        return true;
    }

    /**
     * Loescht erledigte Requests (Status "done"/"error"), deren ProcessedAt
     * vor cutoffMillis liegt. DONE_REQUESTS_VIEW muss nach ProcessedAt
     * aufsteigend sortiert sein, damit beim ersten zu jungen Request
     * abgebrochen werden kann. Fehler hier brechen den Lauf nicht ab.
     */
    private void cleanupRequests(Database db, long cutoffMillis) {
        try {
            View doneView = db.getView(DONE_REQUESTS_VIEW);

            if(doneView == null) {
                notes.add("View '" + DONE_REQUESTS_VIEW + "' nicht gefunden, Aufraeumen uebersprungen");
                return;
            }

            // Erst einsammeln, dann loeschen - Loeschen waehrend der
            // Iteration wuerde die View-Navigation durcheinanderbringen.
            doneView.setAutoUpdate(false);
            List<String> expiredUnids = new ArrayList<String>();

            Document doc = doneView.getFirstDocument();
            while(doc != null) {
                long processed = getProcessedMillis(doc);

                if(processed > cutoffMillis) {
                    doc.recycle();
                    break;
                }

                expiredUnids.add(doc.getUniversalID());
                Document next = doneView.getNextDocument(doc);
                doc.recycle();
                doc = next;
            }
            doneView.recycle();

            for(String unid : expiredUnids) {
                Document expired = db.getDocumentByUNID(unid);
                expired.remove(true);
            }

            deletedCount += expiredUnids.size();

        } catch(Exception e) {
            errorCount++;
            System.out.println("ApiCacheAgent: Fehler beim Aufraeumen der Requests: " + e);
            e.printStackTrace();
        }
    }

    /**
     * ProcessedAt als Millisekunden; 0 wenn das Feld fehlt (wird dann als
     * "sehr alt" behandelt und aufgeraeumt).
     */
    private long getProcessedMillis(Document doc) throws NotesException {
        Vector values = doc.getItemValue("ProcessedAt");

        if(values != null && !values.isEmpty() && values.get(0) instanceof DateTime) {
            return ((DateTime) values.get(0)).toJavaDate().getTime();
        }

        return 0;
    }

    /**
     * Baut den Endpoint des Config-Dokuments mit der gegebenen UNID.
     *
     * @return "" bei Erfolg, sonst eine Fehlerbeschreibung
     */
    private String buildFromConfigUnid(Session session, Database db, String configUnid) {
        try {
            if(configUnid.isEmpty()) {
                return "Request ohne ConfigUNID";
            }

            Document configDoc = db.getDocumentByUNID(configUnid);
            String endpoint = configDoc.getItemValueString("Titel").trim().toLowerCase();

            if(endpoint.isEmpty()) {
                configDoc.recycle();
                return "Config-Dokument " + configUnid + " ohne 'Titel'";
            }

            buildAndStore(session, db, endpoint, configDoc);
            return "";

        } catch(Exception e) {
            errorCount++;
            System.out.println("ApiCacheAgent: Fehler beim Bauen fuer ConfigUNID '" + configUnid + "': " + e);
            e.printStackTrace();
            return e.toString();
        }
    }

    /**
     * Baut alle Endpoints aus CONFIG_VIEW neu. Der Fortschritt steht im
     * Profildokument "ApiCacheState" (Feld "FullRunStatus", fehlgeschlagene
     * Endpoints in "FullRunErrors"). Bricht der Agent-Manager den Lauf ab,
     * z.B. wegen der maximalen Laufzeit, zeigt "FullRunStatus" den Endpoint,
     * an dem er gerade war.
     */
    private void runFullScan(Session session, Database db, Document state) throws Exception {

        long started = System.currentTimeMillis();
        int built = 0;
        Vector<String> errors = new Vector<String>();

        runMode = "Kompletter Lauf";

        View configView = db.getView(CONFIG_VIEW);
        configView.setAutoUpdate(false);

        ViewNavigator nav = configView.createViewNav();
        ViewEntry entry = nav.getFirst();

        while(entry != null) {

            if(!entry.isCategory()) {

                Vector values = entry.getColumnValues();
                String endpoint = (values.size() > 0 && values.get(0) != null)
                    ? values.get(0).toString().trim().toLowerCase()
                    : null;

                if(endpoint != null && !endpoint.isEmpty()) {
                    try {
                        // Dokument direkt vom Entry holen statt ueber einen
                        // zweiten db.getView(CONFIG_VIEW)-Handle: Domino gibt
                        // bei gleichem Viewnamen oft denselben gecachten
                        // Handle zurueck, ein Recycle davon wuerde die View
                        // invalidieren, ueber die hier noch iteriert wird.
                        setRunStatus(state, "laeuft seit " + ((System.currentTimeMillis() - started) / 1000)
                            + " s, " + built + " gebaut, aktuell: " + endpoint);
                        Document configDoc = entry.getDocument();
                        buildAndStore(session, db, endpoint, configDoc);
                        built++;
                    } catch(Exception e) {
                        errorCount++;
                        System.out.println("ApiCacheAgent: Fehler bei Endpoint '" + endpoint + "': " + e);
                        e.printStackTrace();
                        errors.add(endpoint + ": " + e);
                    }
                }
            }

            ViewEntry tmp = nav.getNext(entry);
            entry.recycle();
            entry = tmp;
        }

        nav.recycle();
        configView.recycle();

        String summary = built + " Endpoint(s) gebaut, " + errors.size() + " Fehler, "
            + ((System.currentTimeMillis() - started) / 1000) + " s";

        state.replaceItemValue("FullRunErrors", errors.isEmpty() ? "" : errors);
        setRunStatus(state, "fertig: " + summary);
    }

    private void setRunStatus(Document state, String status) {
        try {
            state.replaceItemValue("FullRunStatus", status);
            state.save(true, false);
        } catch(Exception e) {
            errorCount++;
            System.out.println("ApiCacheAgent: Status konnte nicht gespeichert werden: " + e);
        }
    }

    private void buildAndStore(Session session, Database db, String endpoint, Document configDoc) throws Exception {

        if(configDoc == null) {
            return;
        }

        String configJson = configDoc.getItemValueString("ConfigJson");

        @SuppressWarnings("unchecked")
        Map<String, Object> config;

        try {
            config = (Map<String, Object>) JsonParser.fromJson(
                JsonJavaFactory.instanceEx, configJson
            );
        } catch(Exception e) {
            System.out.println("ApiCacheAgent: ConfigJson fuer Endpoint '" + endpoint
                + "' (Dokument " + configDoc.getUniversalID() + ") ist kein gueltiges JSON. "
                + "Laenge=" + (configJson != null ? configJson.length() : -1)
                + " Inhalt='" + configJson + "'");
            configDoc.recycle();
            throw e;
        }

        configDoc.recycle();

        String json = getData(session, config);
        String etag = hashETag(json);

        Document cacheDoc = findCacheDocument(db, endpoint, config);

        // JSON unveraendert (gleicher ETag) und Dokument schon im aktuellen
        // Format: nichts schreiben. Spart Speichern, Replikation und
        // Indexaktualisierung; LastBuilt bleibt der Zeitpunkt der letzten
        // tatsaechlichen Aenderung.
        if(cacheDoc != null && etag != null
                && etag.equals(cacheDoc.getItemValueString("ETag"))
                && CACHE_FORMAT.equals(cacheDoc.getItemValueString("CacheFormat"))) {
            cacheDoc.recycle();
            unchangedCount++;
            return;
        }

        if(cacheDoc == null) {
            cacheDoc = db.createDocument();
            cacheDoc.replaceItemValue("Form", CACHE_FORM);
            cacheDoc.replaceItemValue("Endpoint", endpoint);
        }

        writeJson(session, cacheDoc, json);

        cacheDoc.replaceItemValue("ETag", etag);
        cacheDoc.replaceItemValue("CacheFormat", CACHE_FORMAT);
        cacheDoc.replaceItemValue("LastBuilt", session.createDateTime(new Date()));

        try {
            cacheDoc.save(true, false);
        } catch(NotesException e) {
            System.out.println("ApiCacheAgent: Speichern fehlgeschlagen fuer Endpoint '" + endpoint
                + "' (JSON " + json.length() + " Zeichen).");
            logItemSizes(endpoint, cacheDoc);
            cacheDoc.recycle();
            throw e;
        }
        cacheDoc.recycle();

        savedCount++;
    }

    /**
     * Sucht ein vorhandenes Cache-Dokument fuer den Endpoint ueber dieselbe,
     * im Config-JSON konfigurierbare View wie ApiServiceBean.getCacheDocument()
     * (Schluessel "cacheView", Fallback DEFAULT_CACHE_VIEW) - schneller,
     * indexierter Lookup statt datenbankweitem Formel-Scan, und konsistent
     * mit dem XPages-Lesepfad.
     */
    private Document findCacheDocument(Database db, String endpoint, Map<String, Object> config) throws Exception {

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
    }

    /**
     * JSON als MIME-Entity statt klassisches Text-Item, um das ~64KB-Limit
     * klassischer Notes-Textfelder zu umgehen (ohne Limit kann das
     * JSON deutlich groesser werden). Base64-kodiert, weil MIME-Zeilen
     * hoechstens 998 Zeichen lang sein duerfen und Domino das einzeilige
     * JSON sonst umbrechen kann; ApiServiceBean.readCachedJson() dekodiert
     * es wieder.
     */
    private void writeJson(Session session, Document doc, String json) throws Exception {

        // Alten Inhalt vollstaendig entfernen. Ein grosses MIME-Item besteht
        // aus mehreren Items gleichen Namens, groessere Teile legt Domino
        // zusaetzlich als Dateianhang ($FILE) ab. Nur das erste Item zu
        // loeschen liess die restlichen Teile und Anhaenge bei jedem Neubau
        // liegen. Das Cache-Dokument hat keine anderen Anhaenge.
        removeItems(doc, "Json", "$FILE");

        // Domino haengt bei jedem Speichern eines MIME-Items eine Zeile an
        // $MIMETrack an. Da das Cache-Dokument bei jedem Lauf neu
        // geschrieben wird, liefe das Feld sonst irgendwann ueber
        // (Textfeld-Grenze ~64KB). Entfernen - beim Speichern traegt Domino
        // nur die aktuelle Zeile wieder ein.
        doc.removeItem("$MIMETrack");

        Stream stream = session.createStream();
        stream.writeText(json);

        MIMEEntity body = doc.createMIMEEntity("Json");
        body.setContentFromText(stream, "application/json; charset=UTF-8", MIMEEntity.ENC_NONE);
        body.encodeContent(MIMEEntity.ENC_BASE64);

        // MIME-Inhalt ins Dokument uebernehmen, bevor es gespeichert wird.
        doc.closeMIMEEntities(true, "Json");

        stream.close();

        // Passt der Inhalt am Stueck in ein Item, kann Domino es als
        // Summary-Feld anlegen - dann greift beim Speichern die 32K-Grenze
        // ("Field is too large (32K)"). Das JSON muss nie in einer Ansicht
        // erscheinen, also ausdruecklich kein Summary-Feld.
        for(Object o : doc.getItems()) {
            Item item = (Item) o;
            if("Json".equalsIgnoreCase(item.getName()) && item.isSummary()) {
                item.setSummary(false);
            }
        }
    }

    /**
     * Gibt bei einem fehlgeschlagenen Speichern die groessten Felder des
     * Dokuments aus (Name, Laenge, Summary), damit sichtbar wird, welches
     * Feld z.B. an die 32K-Grenze stoesst.
     */
    private void logItemSizes(String endpoint, Document doc) {
        try {
            StringBuilder sb = new StringBuilder();
            for(Object o : doc.getItems()) {
                Item item = (Item) o;
                if(item.getValueLength() > 1000) {
                    sb.append(' ').append(item.getName())
                      .append('=').append(item.getValueLength())
                      .append(item.isSummary() ? " (Summary)" : "");
                }
            }
            System.out.println("ApiCacheAgent: Felder ueber 1000 Bytes in Cache-Dokument '" + endpoint + "':"
                + (sb.length() > 0 ? sb.toString() : " keine"));
        } catch(Exception e) {
            System.out.println("ApiCacheAgent: Feldgroessen nicht ermittelbar: " + e);
        }
    }

    /**
     * Entfernt alle Items mit den angegebenen Namen, auch mehrere Items
     * gleichen Namens (MIME-Teile, Dateianhaenge).
     */
    private void removeItems(Document doc, String... names) throws NotesException {
        Vector items = doc.getItems();
        for(Object o : items) {
            Item item = (Item) o;
            for(String name : names) {
                if(name.equalsIgnoreCase(item.getName())) {
                    item.remove();
                    break;
                }
            }
        }
    }

    private String hashETag(String content) {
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

    // -------- DATENAUFBAU (Kopie der Logik aus DataService, siehe Klassenkommentar) --------

    /**
     * Baut das komplette JSON des Endpoints - ohne Limit und ohne start, das
     * Paging passiert erst bei der Auslieferung in ApiServiceBean. Bei "arr"
     * wird das gruppierte Objekt per groupsToJson() geschrieben, damit die
     * Reihenfolge der Bereiche der View entspricht (org.json JSONObject haelt
     * die Schluessel in einer HashMap und wuerfelt sie durcheinander).
     */
    private String getData(Session session, Map<String, Object> config) throws Exception {

        Database db = session.getCurrentDatabase();

        String viewName = (String) config.get("view");
        String jsonType = (String) config.get("art");

        if(jsonType == null) jsonType = "obj";

        View view = db.getView(viewName);
        view.setAutoUpdate(false);

        ViewNavigator nav = view.createViewNav();
        ViewEntry entry = nav.getFirst();

        JSONArray flat = new JSONArray();
        Map<String, JSONArray> groups = new LinkedHashMap<>();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fields =
            (List<Map<String, Object>>) config.get("fields");

        int categoryCol = config.containsKey("titlecol")
                ? ((Number) config.get("titlecol")).intValue()
                : -1;

        while(entry != null) {

            if(entry.isCategory()) {
                entry = nav.getNext(entry);
                continue;
            }

            Vector values = entry.getColumnValues();

            String category = "default";
            if(categoryCol >= 0 && categoryCol < values.size() && values.get(categoryCol) != null) {
                category = values.get(categoryCol).toString();
            }

            JSONObject obj = new JSONObject();

            for(Map<String, Object> f : fields) {

                int col = ((Number) f.get("column")).intValue();
                String json = (String) f.get("json");
                String type = (String) f.get("type");

                Object raw = (col < values.size()) ? values.get(col) : null;

                obj.put(json, convertValue(raw, type));
            }

            if("obj".equals(jsonType) || "both".equals(jsonType)) {
                flat.put(obj);
            }

            if("arr".equals(jsonType) || "both".equals(jsonType)) {

                JSONArray arr = groups.get(category);

                if(arr == null) {
                    arr = new JSONArray();
                    groups.put(category, arr);
                }

                arr.put(obj);
            }

            ViewEntry tmp = nav.getNext(entry);
            entry.recycle();
            entry = tmp;
        }

        view.recycle();
        db.recycle();

        if("arr".equals(jsonType)) {
            return groupsToJson(groups);
        }

        if("both".equals(jsonType)) {
            return "{\"obj\":" + flat.toString() + ",\"arr\":" + groupsToJson(groups) + "}";
        }

        return flat.toString();
    }

    private String groupsToJson(Map<String, JSONArray> groups) {
        StringBuilder sb = new StringBuilder("{");
        for(Map.Entry<String, JSONArray> e : groups.entrySet()) {
            if(sb.length() > 1) {
                sb.append(',');
            }
            sb.append(JSONObject.quote(e.getKey())).append(':').append(e.getValue().toString());
        }
        return sb.append('}').toString();
    }

    private Object convertValue(Object raw, String type)
            throws NotesException {

        // Typ aus der Config normalisieren: "objList", " objlist " oder ein
        // fehlender Typ wuerden sonst an equals/switch vorbeilaufen (null
        // im switch wirft sogar eine NullPointerException).
        type = (type != null) ? type.trim().toLowerCase() : "string";

        // Vor null- und MultiValue-Pruefung: auch eine leere oder
        // mehrwertige Spalte soll ein Array von Objekten ergeben.
        if("objlist".equals(type)) {
            return toObjList(raw);
        }

        if(raw == null) {
            return JSONObject.NULL;
        }

        if(raw instanceof Vector) {
            JSONArray arr = new JSONArray();
            for(Object v : (Vector) raw) {
                arr.put(v != null ? v.toString() : JSONObject.NULL);
            }
            return arr;
        }

        switch(type) {

            case "jsonarray":
                try {
                    return new JSONArray(raw.toString());
                } catch (Exception e) {
                    return new JSONArray();
                }

            case "jsonobject":
                try {
                    return new JSONObject(raw.toString());
                } catch (Exception e) {
                    return new JSONObject();
                }

            case "number":
                if(raw instanceof Number) {
                    return ((Number) raw).doubleValue();
                }
                return Double.parseDouble(raw.toString());

            case "boolean":
                if(raw instanceof Number) {
                    return ((Number) raw).intValue() == 1;
                }
                return Boolean.parseBoolean(raw.toString());

            case "date":
                if(raw instanceof DateTime) {
                    return ((DateTime) raw).getGMTTime();
                }
                return raw.toString();

            case "unixdate":

                if(raw instanceof DateTime) {
                    return ((DateTime) raw).toJavaDate().getTime() / 1000;
                } else if(raw instanceof String) {
                    try {
                        Instant instant = java.time.Instant.parse((String) raw);
                        return instant.getEpochSecond();
                    } catch(Exception e) {
                        SimpleDateFormat sdf = new SimpleDateFormat("dd.MM.yyyy HH:mm:ss");
                        java.util.Date date = null;
                        try {
                            date = sdf.parse((String) raw);
                        } catch (ParseException e1) {
                            e1.printStackTrace();
                        }

                        return date.toInstant().getEpochSecond();
                    }
                }

                return raw.toString();

            case "string":
            default:
                return raw.toString();
        }
    }

    /**
     * "titel~Intranet#link~www.intranet.de|titel~Suche#link~www.google.com"
     * -> [{"titel":"Intranet","link":"www.intranet.de"},{"titel":"Suche","link":"www.google.com"}]
     * "|" trennt die Objekte, "#" die Felder, "~" Name und Wert (nur am
     * ersten "~", der Wert darf also selbst "~" enthalten). Bei einer
     * mehrwertigen Spalte ist jeder Wert ein weiteres Objekt.
     */
    private JSONArray toObjList(Object raw) {
        JSONArray list = new JSONArray();

        if(raw == null) {
            return list;
        }

        String text;
        if(raw instanceof Vector) {
            StringBuilder sb = new StringBuilder();
            for(Object v : (Vector) raw) {
                if(v != null) {
                    sb.append(v.toString()).append('|');
                }
            }
            text = sb.toString();
        } else {
            text = raw.toString();
        }

        for(String record : text.split("\\|")) {
            JSONObject obj = new JSONObject();

            for(String pair : record.split("#")) {
                int sep = pair.indexOf('~');
                if(sep > 0) {
                    obj.put(pair.substring(0, sep).trim(), pair.substring(sep + 1).trim());
                }
            }

            if(obj.length() > 0) {
                list.put(obj);
            }
        }

        return list;
    }
}
