import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.Date;
import java.util.concurrent.*;
import java.util.zip.*;

public class ScmtrPortalServer {
    private static final int PORT = Integer.parseInt(System.getenv().getOrDefault("PORT", "8090"));
    private static final String DB_URL = "jdbc:oracle:thin:@141.148.207.57:1521/pdb1.sub10181056240.elogisolpublicv.oraclevcn.com";
    private static final String DB_USER = "SPJLIVE";
    private static final String DB_PASS = "SPjlive_0112#";

    private static final File BASE_DIR = new File(System.getProperty("user.dir"));
    private static final File PUBLIC_DIR = new File(BASE_DIR, "public");
    private static final File STATE_FILE = new File(BASE_DIR, "portal_state.db");

    // In-memory state persisted to STATE_FILE
    private static final Map<String, String> sfDownloaded = new ConcurrentHashMap<>(); // mtyId -> timestamp|user
    private static final Map<String, String> sfDone = new ConcurrentHashMap<>();       // mtyId -> timestamp|user
    private static final Map<String, String> asrDownloaded = new ConcurrentHashMap<>();// mtyId_expDocId -> timestamp|user
    private static final Map<String, UserSession> sessions = new ConcurrentHashMap<>();

    static class UserSession {
        String username;
        String role; // "SF" or "ASR"
        String displayName;
        UserSession(String u, String r, String d) { username = u; role = r; displayName = d; }
    }

    public static void main(String[] args) throws Exception {
        loadState();
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", PORT), 0);
        server.setExecutor(Executors.newFixedThreadPool(12));

        server.createContext("/", ex -> {
            if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
                String path = ex.getRequestURI().getPath();
                if (path.equals("/") || path.equals("/index.html")) {
                    serveFile(ex, new File(PUBLIC_DIR, "index.html"), "text/html; charset=UTF-8");
                    return;
                }
            }
            sendJson(ex, 404, "{\"error\":\"Not found\"}");
        });

        server.createContext("/api/login", ex -> {
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { sendJson(ex, 405, "{\"error\":\"Method not allowed\"}"); return; }
            String body = readBody(ex);
            Map<String, String> params = parseSimpleJson(body);
            String u = params.getOrDefault("username", "").trim().toLowerCase();
            String p = params.getOrDefault("password", "").trim();

            UserSession sess = null;
            if ((u.equals("sf_user") || u.equals("sf")) && p.equals("sf123")) {
                sess = new UserSession("sf_user", "SF", "ACTL Custodian (SF Desk)");
            } else if ((u.equals("asr_user") || u.equals("asr")) && p.equals("asr123")) {
                sess = new UserSession("asr_user", "ASR", "JKTI Rail (ASR Desk)");
            } else if (u.equals("admin") && p.equals("admin123")) {
                sess = new UserSession("admin", "ADMIN", "Admin (SF + ASR)");
            }

            if (sess == null) {
                sendJson(ex, 401, "{\"error\":\"Invalid username or password\"}");
                return;
            }
            String token = UUID.randomUUID().toString();
            sessions.put(token, sess);
            sendJson(ex, 200, "{\"token\":\"" + token + "\",\"username\":\"" + esc(sess.username) + "\",\"role\":\"" + esc(sess.role) + "\",\"displayName\":\"" + esc(sess.displayName) + "\"}");
        });

        server.createContext("/api/me", ex -> {
            UserSession sess = auth(ex);
            if (sess == null) { sendJson(ex, 401, "{\"error\":\"Unauthorized\"}"); return; }
            sendJson(ex, 200, "{\"username\":\"" + esc(sess.username) + "\",\"role\":\"" + esc(sess.role) + "\",\"displayName\":\"" + esc(sess.displayName) + "\"}");
        });

        server.createContext("/api/sf/list", ex -> {
            UserSession sess = auth(ex);
            if (sess == null) { sendJson(ex, 401, "{\"error\":\"Unauthorized\"}"); return; }
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            int days = parseInt(q.get("days"), 15);
            String mode = q.getOrDefault("mode", "R");
            try {
                String json = fetchSfList(days, mode);
                sendJson(ex, 200, json);
            } catch (Exception e) {
                e.printStackTrace();
                sendJson(ex, 500, "{\"error\":\"" + esc(e.getMessage()) + "\"}");
            }
        });

        server.createContext("/api/sf/download", ex -> {
            UserSession sess = auth(ex);
            if (sess == null) { sendJson(ex, 401, "{\"error\":\"Unauthorized\"}"); return; }
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            long mtyId = Long.parseLong(q.get("mtyContId"));
            try {
                String[] res = buildSfJson(mtyId);
                String fileName = res[0];
                String content = res[1];
                String nowStr = nowDisplay();
                sfDownloaded.put(String.valueOf(mtyId), nowStr + "|" + sess.username);
                sfDone.put(String.valueOf(mtyId), nowStr + "|" + sess.username);
                saveState();

                Headers h = ex.getResponseHeaders();
                h.set("Content-Type", "application/json; charset=UTF-8");
                h.set("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
                h.set("Cache-Control", "no-store");
                byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
            } catch (Exception e) {
                e.printStackTrace();
                sendJson(ex, 500, "{\"error\":\"" + esc(e.getMessage()) + "\"}");
            }
        });

        server.createContext("/api/sf/toggle-done", ex -> {
            UserSession sess = auth(ex);
            if (sess == null) { sendJson(ex, 401, "{\"error\":\"Unauthorized\"}"); return; }
            if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { sendJson(ex, 405, "{\"error\":\"Method not allowed\"}"); return; }
            Map<String, String> p = parseSimpleJson(readBody(ex));
            String mtyId = p.getOrDefault("mtyContId", "");
            boolean done = "true".equalsIgnoreCase(p.getOrDefault("done", "true"));
            if (done) {
                sfDone.put(mtyId, nowDisplay() + "|" + sess.username);
            } else {
                sfDone.remove(mtyId);
            }
            saveState();
            sendJson(ex, 200, "{\"ok\":true,\"sfDone\":" + done + "}");
        });

        server.createContext("/api/asr/list", ex -> {
            UserSession sess = auth(ex);
            if (sess == null) { sendJson(ex, 401, "{\"error\":\"Unauthorized\"}"); return; }
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            int days = parseInt(q.get("days"), 15);
            String mode = q.getOrDefault("mode", "R");
            String filter = q.getOrDefault("filter", "SF_DONE"); // SF_DONE or ALL
            try {
                String json = fetchAsrList(days, mode, filter);
                sendJson(ex, 200, json);
            } catch (Exception e) {
                e.printStackTrace();
                sendJson(ex, 500, "{\"error\":\"" + esc(e.getMessage()) + "\"}");
            }
        });

        server.createContext("/api/asr/download", ex -> {
            UserSession sess = auth(ex);
            if (sess == null) { sendJson(ex, 401, "{\"error\":\"Unauthorized\"}"); return; }
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            long mtyId = Long.parseLong(q.get("mtyContId"));
            long expDocId = Long.parseLong(q.get("expDocId"));
            try {
                String[] res = buildAsrJson(mtyId, expDocId);
                String fileName = res[0];
                String content = res[1];
                String key = mtyId + "_" + expDocId;
                asrDownloaded.put(key, nowDisplay() + "|" + sess.username);
                saveState();

                Headers h = ex.getResponseHeaders();
                h.set("Content-Type", "application/json; charset=UTF-8");
                h.set("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
                h.set("Cache-Control", "no-store");
                byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
            } catch (Exception e) {
                e.printStackTrace();
                sendJson(ex, 500, "{\"error\":\"" + esc(e.getMessage()) + "\"}");
            }
        });

        server.createContext("/api/asr/download-container-zip", ex -> {
            UserSession sess = auth(ex);
            if (sess == null) { sendJson(ex, 401, "{\"error\":\"Unauthorized\"}"); return; }
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            long mtyId = Long.parseLong(q.get("mtyContId"));
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                String contNo = "CONTAINER";
                try (Connection conn = DriverManager.getConnection(DB_URL, DB_USER, DB_PASS)) {
                    try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery("SELECT CONT_NO FROM ACTL.EXP_CONT_ALLOT_DTLS WHERE MTY_CONT_ID=" + mtyId)) {
                        if (rs.next()) contNo = rs.getString(1);
                    }
                    List<Long> docIds = getDocIdsForContainer(conn, mtyId);
                    try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                        for (long docId : docIds) {
                            String[] res = buildAsrJson(mtyId, docId);
                            zos.putNextEntry(new ZipEntry(res[0]));
                            zos.write(res[1].getBytes(StandardCharsets.UTF_8));
                            zos.closeEntry();
                            asrDownloaded.put(mtyId + "_" + docId, nowDisplay() + "|" + sess.username);
                        }
                    }
                }
                saveState();
                byte[] zipBytes = baos.toByteArray();
                Headers h = ex.getResponseHeaders();
                h.set("Content-Type", "application/zip");
                h.set("Content-Disposition", "attachment; filename=\"" + contNo + "_ASR.zip\"");
                ex.sendResponseHeaders(200, zipBytes.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(zipBytes); }
            } catch (Exception e) {
                e.printStackTrace();
                sendJson(ex, 500, "{\"error\":\"" + esc(e.getMessage()) + "\"}");
            }
        });

        server.start();
        System.out.println("SCMTR Portal Server running on http://localhost:" + PORT);
    }

    private static List<ContainerRow> queryContainers(Connection conn, int days, String mode) throws SQLException {
        String modeFilter = "R".equalsIgnoreCase(mode) ? "AND NVL(CS.TPT_MODE, NVL(EEE.TPT_MODE, NVL(EB.TPT_MODE, 'O'))) = 'R' " : "";
        String sql = "SELECT * FROM (" +
                "  SELECT ECAD.MTY_CONT_ID, ECAD.CONT_NO, ECAD.CONT_SIZE, " +
                "         NVL(CS.CUSTOM_SEAL, NVL(EEE.CUSTOM_SEAL, ECAD.CUSTOM_SEAL)) as SEAL_NO, " +
                "         NVL(CS.TPT_MODE, NVL(EEE.TPT_MODE, NVL(EB.TPT_MODE, 'O'))) as TPT_MODE, " +
                "         NVL(PMD.EXP_CUST_REF, 'INMUN1') as PORT_REF, " +
                "         NVL(PMD.PORT_NAME, 'Mundra') as PORT_NAME, " +
                "         NVL(CS.EXAM_DATE, NVL(EEE.CREATED_ON, ECA.ALLOT_DATE)) as SORT_DT, " +
                "         TO_CHAR(NVL(CS.EXAM_DATE, NVL(EEE.CREATED_ON, ECA.ALLOT_DATE)), 'DD-Mon HH24:MI') as DISPLAY_DT, " +
                "         TO_CHAR(NVL(CS.EXAM_DATE, NVL(EEE.CREATED_ON, SYSDATE)), 'YYYYMMDD\"T\"HH24:MI') as EVENT_DT, " +
                "         ROW_NUMBER() OVER (PARTITION BY ECAD.MTY_CONT_ID ORDER BY CS.EXAM_DATE DESC NULLS LAST, ECA.ALLOT_DATE DESC) as RN " +
                "  FROM ACTL.EXP_CONT_ALLOT_DTLS ECAD " +
                "  JOIN ACTL.EXP_CONT_ALLOT ECA ON ECAD.ALLOT_ID = ECA.ALLOT_ID " +
                "  JOIN ACTL.EXPORT_BOOKING EB ON ECA.BOOKING_ID = EB.BOOKING_ID " +
                "  LEFT JOIN ACTL.PORT_MASTER PMD ON EB.POL = PMD.PORT_ID " +
                "  LEFT JOIN ACTL.EXP_CUSTOMS_EXAM_JO CS ON CS.MTY_CONT_ID = ECAD.MTY_CONT_ID " +
                "  LEFT JOIN ACTL.EXP_FACTORY_CLP EEE ON EB.BOOKING_ID = EEE.BOOKING_ID AND EEE.MTY_CONT_ID = ECAD.MTY_CONT_ID " +
                "  WHERE (CS.EXAM_DATE >= SYSDATE - " + days + " OR EEE.CREATED_ON >= SYSDATE - " + days + " OR ECA.ALLOT_DATE >= SYSDATE - " + days + ") " +
                "    AND NVL(CS.CUSTOM_SEAL, NVL(EEE.CUSTOM_SEAL, ECAD.CUSTOM_SEAL)) IS NOT NULL " +
                modeFilter +
                ") WHERE RN = 1 ORDER BY SORT_DT DESC, MTY_CONT_ID DESC";

        List<ContainerRow> list = new ArrayList<>();
        Map<Long, ContainerRow> map = new LinkedHashMap<>();
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                ContainerRow row = new ContainerRow();
                row.mtyContId = rs.getLong("MTY_CONT_ID");
                row.contNo = rs.getString("CONT_NO");
                row.contSize = rs.getInt("CONT_SIZE");
                row.sealNo = rs.getString("SEAL_NO");
                row.tptMode = rs.getString("TPT_MODE");
                row.portRef = rs.getString("PORT_REF");
                row.portName = rs.getString("PORT_NAME");
                row.displayDt = rs.getString("DISPLAY_DT");
                row.eventDt = rs.getString("EVENT_DT");
                list.add(row);
                map.put(row.mtyContId, row);
            }
        }

        if (list.isEmpty()) return list;

        // Track how many containers each EXP_DOC_ID spans
        Map<Long, Integer> sbContCounts = new HashMap<>();
        for (ContainerRow c : list) {
            // populated below
        }

        // Fetch SBs in batches of 500
        List<Long> ids = new ArrayList<>(map.keySet());
        for (int i = 0; i < ids.size(); i += 400) {
            List<Long> sub = ids.subList(i, Math.min(i + 400, ids.size()));
            String inClause = sub.stream().map(String::valueOf).reduce((a, b) -> a + "," + b).orElse("0");
            String sqlSbs = "SELECT MTY_CONT_ID, EXP_DOC_ID, SB_NO, SB_DATE, PACKETS, MCINPCIN, HAS_PCIN, EXPORTER, LEO_POL FROM (" +
                    "  SELECT L.MTY_CONT_ID, SBD.EXP_DOC_ID, SBD.SB_NO, TO_CHAR(SBD.SB_DATE,'YYYYMMDD') as SB_DATE, " +
                    "         NVL(SBD.PACKETS, 0) as PACKETS, NVL(LEO.MCINPCIN, '26PCEG' || SBD.SB_NO) as MCINPCIN, " +
                    "         CASE WHEN LEO.MCINPCIN IS NOT NULL THEN 1 ELSE 0 END as HAS_PCIN, " +
                    "         NVL(SBD.EXPORTER, '') as EXPORTER, LEO.POL as LEO_POL, " +
                    "         ROW_NUMBER() OVER (PARTITION BY L.MTY_CONT_ID, SBD.EXP_DOC_ID ORDER BY LEO.LEO_DATE DESC NULLS LAST) as RN " +
                    "  FROM (" +
                    "    SELECT MTY_CONT_ID, EXP_DOC_ID FROM ACTL.EXP_WH_STU_CONT WHERE MTY_CONT_ID IN (" + inClause + ") " +
                    "    UNION " +
                    "    SELECT MTY_CONT_ID, EXP_DOC_ID FROM ACTL.EXP_FACTORY_CLP_DTLS WHERE MTY_CONT_ID IN (" + inClause + ") " +
                    "  ) L " +
                    "  JOIN ACTL.SHIPPING_BILL_DTLS SBD ON L.EXP_DOC_ID = SBD.EXP_DOC_ID " +
                    "  LEFT JOIN ACTL.LEO_MSG_CHCOEO4 LEO ON SBD.SB_NO = LEO.SB_NO " +
                    ") WHERE RN = 1 ORDER BY MTY_CONT_ID, EXP_DOC_ID";

            try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sqlSbs)) {
                while (rs.next()) {
                    ContainerRow c = map.get(rs.getLong("MTY_CONT_ID"));
                    if (c != null) {
                        SbRow sb = new SbRow();
                        sb.expDocId = rs.getLong("EXP_DOC_ID");
                        sb.sbNo = rs.getString("SB_NO");
                        sb.sbDate = rs.getString("SB_DATE");
                        sb.packets = rs.getInt("PACKETS");
                        sb.mcin = rs.getString("MCINPCIN");
                        sb.hasPcin = rs.getInt("HAS_PCIN") == 1;
                        sb.exporter = rs.getString("EXPORTER");
                        sb.leoPol = rs.getString("LEO_POL");
                        if (c.portRef == null || c.portRef.isEmpty()) c.portRef = sb.leoPol != null ? sb.leoPol : "INMUN1";
                        c.sbs.add(sb);
                    }
                }
            }
        }
        list.removeIf(c -> c.sbs.isEmpty());
        Map<Long, Integer> docContCount = new HashMap<>();
        for (ContainerRow c : list) {
            for (SbRow s : c.sbs) {
                docContCount.merge(s.expDocId, 1, Integer::sum);
            }
        }
        for (ContainerRow c : list) {
            for (SbRow s : c.sbs) {
                s.sbContCount = docContCount.getOrDefault(s.expDocId, 1);
            }
        }
        return list;
    }

    private static String fetchSfList(int days, String mode) throws Exception {
        String curDate = new SimpleDateFormat("yyyyMMdd").format(new Date());
        try (Connection conn = DriverManager.getConnection(DB_URL, DB_USER, DB_PASS)) {
            List<ContainerRow> rows = queryContainers(conn, days, mode);
            StringBuilder sb = new StringBuilder("{\"rows\":[");
            boolean first = true;
            for (ContainerRow c : rows) {
                String idStr = String.valueOf(c.mtyContId);
                String dlInfo = sfDownloaded.get(idStr);
                String doneInfo = sfDone.get(idStr);
                String fileName = "F_CUCHE01_SF_INFBD6ACTLEDI_" + c.mtyContId + "_" + curDate + "_DEC.json";

                for (SbRow s : c.sbs) {
                    if (!first) sb.append(",");
                    first = false;
                    sb.append("{");
                    sb.append("\"mtyContId\":").append(c.mtyContId).append(",");
                    sb.append("\"expDocId\":").append(s.expDocId).append(",");
                    sb.append("\"contNo\":\"").append(esc(c.contNo)).append("\",");
                    sb.append("\"contSize\":").append(c.contSize).append(",");
                    sb.append("\"sealNo\":\"").append(esc(c.sealNo)).append("\",");
                    sb.append("\"tptMode\":\"").append(esc(c.tptMode)).append("\",");
                    sb.append("\"portRef\":\"").append(esc(c.portRef)).append("\",");
                    sb.append("\"displayDt\":\"").append(esc(c.displayDt)).append("\",");
                    sb.append("\"sbCount\":").append(c.sbs.size()).append(",");
                    sb.append("\"hasPcin\":").append(s.hasPcin).append(",");
                    sb.append("\"sbContCount\":").append(s.sbContCount).append(",");
                    sb.append("\"sbNo\":\"").append(esc(s.sbNo)).append("\",");
                    sb.append("\"sbDate\":\"").append(esc(s.sbDate)).append("\",");
                    sb.append("\"mcin\":\"").append(esc(s.mcin)).append("\",");
                    sb.append("\"packets\":").append(s.packets).append(",");
                    sb.append("\"hasPcin\":").append(s.hasPcin).append(",");
                    sb.append("\"sbContCount\":").append(s.sbContCount).append(",");
                    sb.append("\"fileName\":\"").append(esc(fileName)).append("\",");
                    sb.append("\"sfDownloaded\":").append(dlInfo != null).append(",");
                    sb.append("\"sfDone\":").append(doneInfo != null).append(",");
                    sb.append("\"asrDone\":").append(asrDownloaded.containsKey(c.mtyContId + "_" + s.expDocId)).append(",");
                    sb.append("\"downloadedAt\":\"").append(esc(dlInfo != null ? dlInfo.split("\\|")[0] : "")).append("\"");
                    sb.append("}");
                }
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    private static String fetchAsrList(int days, String mode, String filter) throws Exception {
        String curDate = new SimpleDateFormat("yyyyMMdd").format(new Date());
        try (Connection conn = DriverManager.getConnection(DB_URL, DB_USER, DB_PASS)) {
            List<ContainerRow> rows = queryContainers(conn, days, mode);
            StringBuilder sb = new StringBuilder("{\"rows\":[");
            boolean first = true;
            for (ContainerRow c : rows) {
                boolean isSfDone = sfDone.containsKey(String.valueOf(c.mtyContId));
                if ("SF_DONE".equalsIgnoreCase(filter) && !isSfDone) continue;

                boolean isSingle = (c.sbs.size() == 1);
                String loadStatus = isSingle ? "F" : "P";
                String sender = "R".equalsIgnoreCase(c.tptMode) ? "JKTICTOEDI" : "INFBD6ACTLEDI";

                for (SbRow s : c.sbs) {
                    if (!s.hasPcin) continue; // Only show SBs with valid PCIN/MCIN & Seal ready for ASR
                    if (!first) sb.append(",");
                    first = false;
                    long jobNo = isSingle ? c.mtyContId : s.expDocId;
                    String fileName = "F_TRCHE02_ASR_" + sender + "_" + jobNo + "_" + curDate + "_DEC.json";
                    String key = c.mtyContId + "_" + s.expDocId;
                    String dlInfo = asrDownloaded.get(key);

                    sb.append("{");
                    sb.append("\"mtyContId\":").append(c.mtyContId).append(",");
                    sb.append("\"expDocId\":").append(s.expDocId).append(",");
                    sb.append("\"jobNo\":").append(jobNo).append(",");
                    sb.append("\"contNo\":\"").append(esc(c.contNo)).append("\",");
                    sb.append("\"contSize\":").append(c.contSize).append(",");
                    sb.append("\"sealNo\":\"").append(esc(c.sealNo)).append("\",");
                    sb.append("\"tptMode\":\"").append(esc(c.tptMode)).append("\",");
                    sb.append("\"portRef\":\"").append(esc(c.portRef)).append("\",");
                    sb.append("\"displayDt\":\"").append(esc(c.displayDt)).append("\",");
                    sb.append("\"sbNo\":\"").append(esc(s.sbNo)).append("\",");
                    sb.append("\"sbDate\":\"").append(esc(s.sbDate)).append("\",");
                    sb.append("\"mcin\":\"").append(esc(s.mcin)).append("\",");
                    sb.append("\"packets\":").append(s.packets).append(",");
                    sb.append("\"hasPcin\":").append(s.hasPcin).append(",");
                    sb.append("\"sbContCount\":").append(s.sbContCount).append(",");
                    sb.append("\"exporter\":\"").append(esc(s.exporter)).append("\",");
                    sb.append("\"mcin\":\"").append(esc(s.mcin)).append("\",");
                    sb.append("\"sbCount\":").append(c.sbs.size()).append(",");
                    sb.append("\"hasPcin\":").append(s.hasPcin).append(",");
                    sb.append("\"sbContCount\":").append(s.sbContCount).append(",");
                    sb.append("\"loadStatus\":\"").append(loadStatus).append("\",");
                    sb.append("\"sfDone\":").append(isSfDone).append(",");
                    sb.append("\"fileName\":\"").append(esc(fileName)).append("\",");
                    sb.append("\"asrDownloaded\":").append(dlInfo != null).append(",");
                    sb.append("\"downloadedAt\":\"").append(esc(dlInfo != null ? dlInfo.split("\\|")[0] : "")).append("\"");
                    sb.append("}");
                }
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    private static String[] buildSfJson(long mtyContId) throws Exception {
        String curDate = new SimpleDateFormat("yyyyMMdd").format(new Date());
        String curTime = "T" + new SimpleDateFormat("HH:mm").format(new Date());
        try (Connection conn = DriverManager.getConnection(DB_URL, DB_USER, DB_PASS)) {
            ContainerRow c = loadSingleContainer(conn, mtyContId);
            if (c == null) throw new RuntimeException("Container not found: " + mtyContId);

            String isoSize = (c.contSize == 20) ? "2200" : "4400";
            int totalPkts = c.sbs.stream().mapToInt(x -> x.packets).sum();
            String loadStatus = (c.sbs.size() == 1) ? "F" : "P";
            String senderId = "INFBD6ACTLEDI";
            String fileName = "F_CUCHE01_SF_" + senderId + "_" + mtyContId + "_" + curDate + "_DEC.json";

            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            sb.append("  \"headerField\": {\n");
            sb.append("    \"indicator\": \"P\",\n");
            sb.append("    \"messageID\": \"CUCHE01\",\n");
            sb.append("    \"sequenceOrControlNumber\": ").append(mtyContId).append(",\n");
            sb.append("    \"date\": \"").append(curDate).append("\",\n");
            sb.append("    \"time\": \"").append(curTime).append("\",\n");
            sb.append("    \"reportingEvent\": \"SF\",\n");
            sb.append("    \"senderID\": \"").append(senderId).append("\",\n");
            sb.append("    \"receiverID\": \"INFBD6\",\n");
            sb.append("    \"versionNo\": \"1.0\"\n");
            sb.append("  },\n");
            sb.append("  \"master\": {\n");
            sb.append("    \"declaration\": {\n");
            sb.append("      \"messageType\": \"F\",\n");
            sb.append("      \"portOfReporting\": \"INFBD6\",\n");
            sb.append("      \"jobNo\": ").append(mtyContId).append(",\n");
            sb.append("      \"jobDate\": \"").append(curDate).append("\",\n");
            sb.append("      \"reportingEvent\": \"SF\"\n");
            sb.append("    },\n");
            sb.append("    \"location\": {\n");
            sb.append("      \"reportingPartyType\": \"C\",\n");
            sb.append("      \"reportingPartyCode\": \"AAACA4228K\",\n");
            sb.append("      \"reportingLocationCode\": \"INFBD6ACT1\",\n");
            sb.append("      \"reportingLocationName\": \"INFBD6ACT1\",\n");
            sb.append("      \"authorisedPersonPAN\": \"ADKPG9702G\"\n");
            sb.append("    },\n");
            sb.append("    \"cargoContainer\": [\n");
            sb.append("      {\n");
            sb.append("        \"messageType\": \"F\",\n");
            sb.append("        \"equipmentSequenceNo\": 1,\n");
            sb.append("        \"equipmentID\": \"").append(c.contNo).append("\",\n");
            sb.append("        \"equipmentType\": \"CN\",\n");
            sb.append("        \"equipmentSize\": \"").append(isoSize).append("\",\n");
            sb.append("        \"equipmentLoadStatus\": \"FCL\",\n");
            sb.append("        \"finalDestinationLocation\": \"").append(c.portRef).append("ACS1\",\n");
            sb.append("        \"eventDate\": \"").append(c.eventDt).append("\",\n");
            sb.append("        \"equipmentSealType\": \"BTSL\",\n");
            sb.append("        \"equipmentSealNumber\": \"").append(c.sealNo).append("\",\n");
            sb.append("        \"equipmentStatus\": \"94\",\n");
            sb.append("        \"equipmentQuantity\": ").append(totalPkts).append(",\n");
            sb.append("        \"equipmentQUC\": \"PKG\",\n");
            sb.append("        \"cargoDetails\": [\n");
            for (int i = 0; i < c.sbs.size(); i++) {
                SbRow s = c.sbs.get(i);
                if (i > 0) sb.append(",\n");
                sb.append("          {\n");
                sb.append("            \"messageType\": \"F\",\n");
                sb.append("            \"cargoSequenceNo\": ").append(i + 1).append(",\n");
                sb.append("            \"documentType\": \"ESB\",\n");
                sb.append("            \"documentSite\": \"INFBD6\",\n");
                sb.append("            \"documentNumber\": \"").append(s.sbNo).append("\",\n");
                sb.append("            \"documentDate\": \"").append(s.sbDate).append("\",\n");
                sb.append("            \"shipmentLoadStatus\": \"").append(loadStatus).append("\",\n");
                sb.append("            \"packageType\": \"P\",\n");
                sb.append("            \"quantity\": ").append(s.packets).append(",\n");
                sb.append("            \"packetsFrom\": 1,\n");
                sb.append("            \"packetsTo\": ").append(s.packets).append(",\n");
                sb.append("            \"packUQC\": \"PKG\",\n");
                sb.append("            \"mcinPcin\": \"").append(s.mcin).append("\"\n");
                sb.append("          }");
            }
            sb.append("\n        ]\n");
            sb.append("      }\n");
            sb.append("    ]\n");
            sb.append("  }\n");
            sb.append("}\n");
            return new String[]{fileName, sb.toString()};
        }
    }

    private static String[] buildAsrJson(long mtyContId, long expDocId) throws Exception {
        String curDate = new SimpleDateFormat("yyyyMMdd").format(new Date());
        String curTime = "T" + new SimpleDateFormat("HH:mm").format(new Date());
        try (Connection conn = DriverManager.getConnection(DB_URL, DB_USER, DB_PASS)) {
            ContainerRow c = loadSingleContainer(conn, mtyContId);
            if (c == null) throw new RuntimeException("Container not found: " + mtyContId);

            SbRow targetSb = c.sbs.stream().filter(x -> x.expDocId == expDocId).findFirst()
                    .orElseThrow(() -> new RuntimeException("SB not found: " + expDocId));

            boolean isSingle = (c.sbs.size() == 1);
            String shpLoadStatus = isSingle ? "F" : "P";
            long jobNo = isSingle ? mtyContId : expDocId;
            boolean isRail = "R".equalsIgnoreCase(c.tptMode);
            String senderId = isRail ? "JKTICTOEDI" : "INFBD6ACTLEDI";
            String personPan = isRail ? "FIYPS8268B" : "ADKPG9702G";
            String isoSize = (c.contSize == 20) ? "2210" : "4400";
            String fileName = "F_TRCHE02_ASR_" + senderId + "_" + jobNo + "_" + curDate + "_DEC.json";

            String json = "{\n" +
                    "  \"headerField\": {\n" +
                    "    \"indicator\": \"P\",\n" +
                    "    \"messageID\": \"TRCHE02\",\n" +
                    "    \"sequenceOrControlNumber\": " + jobNo + ",\n" +
                    "    \"date\": \"" + curDate + "\",\n" +
                    "    \"time\": \"" + curTime + "\",\n" +
                    "    \"reportingEvent\": \"ASR\",\n" +
                    "    \"senderID\": \"" + senderId + "\",\n" +
                    "    \"receiverID\": \"INFBD6\",\n" +
                    "    \"versionNo\": \"1\"\n" +
                    "  },\n" +
                    "  \"master\": {\n" +
                    "    \"declaration\": {\n" +
                    "      \"messageType\": \"F\",\n" +
                    "      \"portOfReporting\": \"INFBD6\",\n" +
                    "      \"jobNo\": " + jobNo + ",\n" +
                    "      \"jobDate\": \"" + curDate + "\",\n" +
                    "      \"reportingEvent\": \"ASR\"\n" +
                    "    },\n" +
                    "    \"location\": {\n" +
                    "      \"reportingPartyType\": \"ATP\",\n" +
                    "      \"reportingPartyCode\": \"AAACA4228K\",\n" +
                    "      \"reportingLocationCode\": \"INFBD6ACT1\",\n" +
                    "      \"reportingLocationName\": \"INFBD6ACT1\",\n" +
                    "      \"authorisedPersonPAN\": \"" + personPan + "\"\n" +
                    "    },\n" +
                    "    \"cargoDetails\": [\n" +
                    "      {\n" +
                    "        \"messageType\": \"F\",\n" +
                    "        \"cargoSequenceNo\": 1,\n" +
                    "        \"documentType\": \"ESB\",\n" +
                    "        \"documentSite\": \"INFBD6\",\n" +
                    "        \"documentNo\": " + targetSb.sbNo + ",\n" +
                    "        \"documentDate\": \"" + targetSb.sbDate + "\",\n" +
                    "        \"shipmentLoadStatus\": \"" + shpLoadStatus + "\",\n" +
                    "        \"packageType\": \"P\",\n" +
                    "        \"quantity\": " + targetSb.packets + ",\n" +
                    "        \"MCINPCIN\": \"" + targetSb.mcin + "\",\n" +
                    "        \"cargoContainer\": [\n" +
                    "          {\n" +
                    "            \"messageType\": \"F\",\n" +
                    "            \"equipmentSequenceNo\": 1,\n" +
                    "            \"equipmentID\": \"" + c.contNo + "\",\n" +
                    "            \"equipmentType\": \"CN\",\n" +
                    "            \"equipmentSize\": \"" + isoSize + "\",\n" +
                    "            \"equipmentLoadStatus\": \"FCL\",\n" +
                    "            \"finalDestinationLocation\": \"" + c.portRef + "ACS1\",\n" +
                    "            \"eventDate\": \"" + c.eventDt + "\",\n" +
                    "            \"equipmentSealType\": \"BTSL\",\n" +
                    "            \"equipmentSealNumber\": \"" + c.sealNo + "\",\n" +
                    "            \"equipmentStatus\": \"94\",\n" +
                    "            \"equipmentQuantity\": " + targetSb.packets + ",\n" +
                    "            \"equipmentQUC\": \"PKG\"\n" +
                    "          }\n" +
                    "        ],\n" +
                    "        \"cargoItnry\": [\n" +
                    "          {\n" +
                    "            \"prtOfCallSeqNmbr\": 1,\n" +
                    "            \"prtOfCallCdd\": \"" + c.portRef + "\",\n" +
                    "            \"prtOfCallName\": \"" + c.portName + "\",\n" +
                    "            \"nxtPrtOfCallCdd\": \"" + c.portRef + "\",\n" +
                    "            \"nxtPrtOfCallName\": \"" + c.portName + "\",\n" +
                    "            \"modeOfTrnsprt\": \"1\"\n" +
                    "          }\n" +
                    "        ]\n" +
                    "      }\n" +
                    "    ]\n" +
                    "  }\n" +
                    "}\n";
            return new String[]{fileName, json};
        }
    }

    private static ContainerRow loadSingleContainer(Connection conn, long mtyContId) throws SQLException {
        String sql = "SELECT ECAD.MTY_CONT_ID, ECAD.CONT_NO, ECAD.CONT_SIZE, " +
                "NVL(CS.CUSTOM_SEAL, NVL(EEE.CUSTOM_SEAL, ECAD.CUSTOM_SEAL)) as SEAL_NO, " +
                "NVL(CS.TPT_MODE, NVL(EEE.TPT_MODE, NVL(EB.TPT_MODE, 'O'))) as TPT_MODE, " +
                "NVL(PMD.EXP_CUST_REF, 'INMUN1') as PORT_REF, " +
                "NVL(PMD.PORT_NAME, 'Mundra') as PORT_NAME, " +
                "NVL(TO_CHAR(CS.EXAM_DATE, 'YYYYMMDD\"T\"HH24:MI'), " +
                "    NVL(TO_CHAR(EEE.CREATED_ON, 'YYYYMMDD\"T\"HH24:MI'), TO_CHAR(SYSDATE, 'YYYYMMDD\"T\"HH24:MI'))) as EVENT_DT " +
                "FROM ACTL.EXP_CONT_ALLOT_DTLS ECAD " +
                "JOIN ACTL.EXP_CONT_ALLOT ECA ON ECAD.ALLOT_ID = ECA.ALLOT_ID " +
                "JOIN ACTL.EXPORT_BOOKING EB ON ECA.BOOKING_ID = EB.BOOKING_ID " +
                "LEFT JOIN ACTL.PORT_MASTER PMD ON EB.POL = PMD.PORT_ID " +
                "LEFT JOIN ACTL.EXP_CUSTOMS_EXAM_JO CS ON CS.MTY_CONT_ID = ECAD.MTY_CONT_ID " +
                "LEFT JOIN ACTL.EXP_FACTORY_CLP EEE ON EB.BOOKING_ID = EEE.BOOKING_ID AND EEE.MTY_CONT_ID = ECAD.MTY_CONT_ID " +
                "WHERE ECAD.MTY_CONT_ID = " + mtyContId + " AND ROWNUM = 1";
        ContainerRow c = null;
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            if (rs.next()) {
                c = new ContainerRow();
                c.mtyContId = rs.getLong("MTY_CONT_ID");
                c.contNo = rs.getString("CONT_NO");
                c.contSize = rs.getInt("CONT_SIZE");
                c.sealNo = rs.getString("SEAL_NO");
                c.tptMode = rs.getString("TPT_MODE");
                c.portRef = rs.getString("PORT_REF");
                c.portName = rs.getString("PORT_NAME");
                c.eventDt = rs.getString("EVENT_DT");
            }
        }
        if (c == null) return null;

        String sqlSbs = "SELECT EXP_DOC_ID, SB_NO, SB_DATE, PACKETS, MCINPCIN FROM (" +
                "  SELECT SBD.EXP_DOC_ID, SBD.SB_NO, TO_CHAR(SBD.SB_DATE,'YYYYMMDD') as SB_DATE, SBD.PACKETS, " +
                "         NVL(LEO.MCINPCIN, '26PCEG' || SBD.SB_NO) as MCINPCIN, " +
                "         ROW_NUMBER() OVER (PARTITION BY SBD.EXP_DOC_ID ORDER BY LEO.LEO_DATE DESC NULLS LAST) as RN " +
                "  FROM ACTL.SHIPPING_BILL_DTLS SBD " +
                "  LEFT JOIN ACTL.LEO_MSG_CHCOEO4 LEO ON SBD.SB_NO = LEO.SB_NO " +
                "  WHERE SBD.EXP_DOC_ID IN (" +
                "    SELECT EXP_DOC_ID FROM ACTL.EXP_WH_STU_CONT WHERE MTY_CONT_ID = " + mtyContId +
                "    UNION " +
                "    SELECT EXP_DOC_ID FROM ACTL.EXP_FACTORY_CLP_DTLS WHERE MTY_CONT_ID = " + mtyContId +
                "  )" +
                ") WHERE RN = 1 ORDER BY EXP_DOC_ID";
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sqlSbs)) {
            while (rs.next()) {
                SbRow sb = new SbRow();
                sb.expDocId = rs.getLong("EXP_DOC_ID");
                sb.sbNo = rs.getString("SB_NO");
                sb.sbDate = rs.getString("SB_DATE");
                sb.packets = rs.getInt("PACKETS");
                sb.mcin = rs.getString("MCINPCIN");
                c.sbs.add(sb);
            }
        }
        return c;
    }

    private static List<Long> getDocIdsForContainer(Connection conn, long mtyContId) throws SQLException {
        List<Long> ids = new ArrayList<>();
        String sql = "SELECT DISTINCT EXP_DOC_ID FROM (" +
                "  SELECT EXP_DOC_ID FROM ACTL.EXP_WH_STU_CONT WHERE MTY_CONT_ID = " + mtyContId +
                "  UNION " +
                "  SELECT EXP_DOC_ID FROM ACTL.EXP_FACTORY_CLP_DTLS WHERE MTY_CONT_ID = " + mtyContId +
                ") ORDER BY EXP_DOC_ID";
        try (Statement s = conn.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) ids.add(rs.getLong(1));
        }
        return ids;
    }

    static class ContainerRow {
        long mtyContId;
        String contNo, sealNo, tptMode, portRef, portName, displayDt, eventDt;
        int contSize;
        List<SbRow> sbs = new ArrayList<>();
    }
    static class SbRow {
        long expDocId;
        String sbNo, sbDate, mcin, exporter, leoPol;
        int packets, sbContCount = 1;
        boolean hasPcin;
    }

    private static UserSession auth(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        if (h != null && h.startsWith("Bearer ")) {
            return sessions.get(h.substring(7).trim());
        }
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        if (q.containsKey("token")) return sessions.get(q.get("token"));
        return null;
    }

    private static synchronized void loadState() {
        if (!STATE_FILE.exists()) return;
        try (BufferedReader br = new BufferedReader(new FileReader(STATE_FILE))) {
            String line;
            while ((line = br.readLine()) != null) {
                String[] parts = line.split("\t", 3);
                if (parts.length < 3) continue;
                if ("SF_DL".equals(parts[0])) sfDownloaded.put(parts[1], parts[2]);
                else if ("SF_DONE".equals(parts[0])) sfDone.put(parts[1], parts[2]);
                else if ("ASR_DL".equals(parts[0])) asrDownloaded.put(parts[1], parts[2]);
            }
        } catch (Exception ignored) {}
    }

    private static synchronized void saveState() {
        try (PrintWriter pw = new PrintWriter(new FileWriter(STATE_FILE))) {
            sfDownloaded.forEach((k, v) -> pw.println("SF_DL\t" + k + "\t" + v));
            sfDone.forEach((k, v) -> pw.println("SF_DONE\t" + k + "\t" + v));
            asrDownloaded.forEach((k, v) -> pw.println("ASR_DL\t" + k + "\t" + v));
        } catch (Exception ignored) {}
    }

    private static String nowDisplay() { return new SimpleDateFormat("dd-MMM HH:mm").format(new Date()); }
    private static int parseInt(String s, int def) { try { return Integer.parseInt(s); } catch (Exception e) { return def; } }

    private static void serveFile(HttpExchange ex, File f, String ct) throws IOException {
        if (!f.exists()) { sendJson(ex, 404, "{\"error\":\"File not found\"}"); return; }
        byte[] bytes = Files.readAllBytes(f.toPath());
        ex.getResponseHeaders().set("Content-Type", ct);
        ex.getResponseHeaders().set("Cache-Control", "no-store, no-cache, must-revalidate");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }

    private static void sendJson(HttpExchange ex, int code, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }

    private static String readBody(HttpExchange ex) throws IOException {
        try (InputStream is = ex.getRequestBody()) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<>();
        if (q == null || q.isEmpty()) return m;
        for (String pair : q.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) m.put(URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    private static Map<String, String> parseSimpleJson(String json) {
        Map<String, String> m = new HashMap<>();
        if (json == null) return m;
        String clean = json.trim().replaceAll("^\\{|\\}$", "");
        for (String part : clean.split(",")) {
            String[] kv = part.split(":", 2);
            if (kv.length == 2) {
                String k = kv[0].trim().replaceAll("^\"|\"$", "");
                String v = kv[1].trim().replaceAll("^\"|\"$", "");
                m.put(k, v);
            }
        }
        return m;
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }
}
