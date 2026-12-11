<%@ WebHandler Language="C#" Class="ScmtrApiHandler" %>

using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data;
using System.IO;
using System.Linq;
using System.Text;
using System.Web;
using System.Web.Script.Serialization;
using Oracle.ManagedDataAccess.Client;

public class ScmtrApiHandler : IHttpHandler {
    private const string DB_CONN = "Data Source=141.148.207.57:1521/pdb1.sub10181056240.elogisolpublicv.oraclevcn.com;User Id=SPJLIVE;Password=SPjlive_0112#;";

    private static readonly ConcurrentDictionary<string, UserSession> Sessions = new ConcurrentDictionary<string, UserSession>();
    private static readonly ConcurrentDictionary<string, string> SfDownloaded = new ConcurrentDictionary<string, string>();
    private static readonly ConcurrentDictionary<string, string> SfDone = new ConcurrentDictionary<string, string>();
    private static readonly ConcurrentDictionary<string, string> AsrDownloaded = new ConcurrentDictionary<string, string>();
    private static bool _stateLoaded = false;
    private static readonly object _stateLock = new object();

    public bool IsReusable { get { return false; } }

    public class UserSession {
        public string Username;
        public string Role;
        public string DisplayName;
    }

    public class SbRow {
        public long ExpDocId;
        public string SbNo = "", SbDate = "", Mcin = "", Exporter = "", LeoPol = "";
        public int Packets, SbContCount = 1;
        public bool HasPcin;
    }

    public class ContainerRow {
        public long MtyContId;
        public string ContNo = "", SealNo = "", TptMode = "", PortRef = "INMUN1", PortName = "Mundra", DisplayDt = "", EventDt = "";
        public int ContSize;
        public List<SbRow> Sbs = new List<SbRow>();
    }

    public void ProcessRequest(HttpContext ctx) {
        EnsureStateLoaded(ctx);
        ctx.Response.Cache.SetCacheability(HttpCacheability.NoCache);
        ctx.Response.Cache.SetNoStore();

        string action = (ctx.Request["action"] ?? "").Trim().ToLower();
        try {
            if (action == "login") {
                HandleLogin(ctx);
                return;
            }
            UserSession sess = Auth(ctx);
            if (sess == null) {
                SendJson(ctx, 401, "{\"error\":\"Unauthorized\"}");
                return;
            }
            if (action == "me") {
                SendJson(ctx, 200, new JavaScriptSerializer().Serialize(new {
                    username = sess.Username,
                    role = sess.Role,
                    displayName = sess.DisplayName
                }));
            } else if (action == "sf_list") {
                int days = ParseInt(ctx.Request["days"], 15);
                string mode = ctx.Request["mode"] ?? "R";
                SendJson(ctx, 200, FetchSfList(days, mode));
            } else if (action == "sf_download") {
                long mtyId = long.Parse(ctx.Request["mtyContId"]);
                string[] res = BuildSfJson(mtyId);
                string nowStr = DateTime.Now.ToString("dd-MMM HH:mm");
                SfDownloaded[mtyId.ToString()] = nowStr + "|" + sess.Username;
                SfDone[mtyId.ToString()] = nowStr + "|" + sess.Username;
                SaveState(ctx);
                SendDownload(ctx, res[0], res[1]);
            } else if (action == "asr_list") {
                int days = ParseInt(ctx.Request["days"], 15);
                string mode = ctx.Request["mode"] ?? "R";
                string filter = ctx.Request["filter"] ?? "ALL";
                SendJson(ctx, 200, FetchAsrList(days, mode, filter));
            } else if (action == "asr_download") {
                long mtyId = long.Parse(ctx.Request["mtyContId"]);
                long expDocId = long.Parse(ctx.Request["expDocId"]);
                string[] res = BuildAsrJson(mtyId, expDocId);
                string nowStr = DateTime.Now.ToString("dd-MMM HH:mm");
                AsrDownloaded[mtyId + "_" + expDocId] = nowStr + "|" + sess.Username;
                SaveState(ctx);
                SendDownload(ctx, res[0], res[1]);
            } else {
                SendJson(ctx, 404, "{\"error\":\"Unknown action\"}");
            }
        } catch (Exception ex) {
            SendJson(ctx, 500, "{\"error\":\"" + Esc(ex.Message) + "\"}");
        }
    }

    private void HandleLogin(HttpContext ctx) {
        string body;
        using (var sr = new StreamReader(ctx.Request.InputStream, Encoding.UTF8)) {
            body = sr.ReadToEnd();
        }
        var data = new JavaScriptSerializer().Deserialize<Dictionary<string, string>>(body) ?? new Dictionary<string, string>();
        string u = (data.ContainsKey("username") ? data["username"] : "").Trim().ToLower();
        string p = (data.ContainsKey("password") ? data["password"] : "").Trim();

        UserSession sess = null;
        if ((u == "sf_user" || u == "sf") && p == "sf123") {
            sess = new UserSession { Username = "sf_user", Role = "SF", DisplayName = "ACTL Custodian (SF Desk)" };
        } else if ((u == "asr_user" || u == "asr") && p == "asr123") {
            sess = new UserSession { Username = "asr_user", Role = "ASR", DisplayName = "JKTI Rail (ASR Desk)" };
        } else if (u == "admin" && p == "admin123") {
            sess = new UserSession { Username = "admin", Role = "ADMIN", DisplayName = "Admin (SF + ASR)" };
        }

        if (sess == null) {
            SendJson(ctx, 401, "{\"error\":\"Invalid username or password\"}");
            return;
        }
        string token = Guid.NewGuid().ToString();
        Sessions[token] = sess;
        SendJson(ctx, 200, new JavaScriptSerializer().Serialize(new {
            token = token,
            username = sess.Username,
            role = sess.Role,
            displayName = sess.DisplayName
        }));
    }

    private UserSession Auth(HttpContext ctx) {
        string h = ctx.Request.Headers["Authorization"];
        if (!string.IsNullOrEmpty(h) && h.StartsWith("Bearer ")) {
            UserSession s;
            if (Sessions.TryGetValue(h.Substring(7).Trim(), out s)) return s;
        }
        string t = ctx.Request["token"];
        if (!string.IsNullOrEmpty(t)) {
            UserSession s;
            if (Sessions.TryGetValue(t.Trim(), out s)) return s;
        }
        return null;
    }

    private List<ContainerRow> QueryContainers(OracleConnection conn, int days, string mode) {
        string modeFilter = string.Equals(mode, "R", StringComparison.OrdinalIgnoreCase)
            ? "AND NVL(CS.TPT_MODE, NVL(EEE.TPT_MODE, NVL(EB.TPT_MODE, 'O'))) = 'R' "
            : "";

        string sql = @"SELECT * FROM (
          SELECT ECAD.MTY_CONT_ID, ECAD.CONT_NO, ECAD.CONT_SIZE,
                 NVL(CS.CUSTOM_SEAL, NVL(EEE.CUSTOM_SEAL, ECAD.CUSTOM_SEAL)) as SEAL_NO,
                 NVL(CS.TPT_MODE, NVL(EEE.TPT_MODE, NVL(EB.TPT_MODE, 'O'))) as TPT_MODE,
                 NVL(PMD.EXP_CUST_REF, 'INMUN1') as PORT_REF,
                 NVL(PMD.PORT_NAME, 'Mundra') as PORT_NAME,
                 NVL(CS.EXAM_DATE, NVL(EEE.CREATED_ON, ECA.ALLOT_DATE)) as SORT_DT,
                 TO_CHAR(NVL(CS.EXAM_DATE, NVL(EEE.CREATED_ON, ECA.ALLOT_DATE)), 'DD-Mon HH24:MI') as DISPLAY_DT,
                 TO_CHAR(NVL(CS.EXAM_DATE, NVL(EEE.CREATED_ON, SYSDATE)), 'YYYYMMDD""T""HH24:MI') as EVENT_DT,
                 ROW_NUMBER() OVER (PARTITION BY ECAD.MTY_CONT_ID ORDER BY CS.EXAM_DATE DESC NULLS LAST, ECA.ALLOT_DATE DESC) as RN
          FROM ACTL.EXP_CONT_ALLOT_DTLS ECAD
          JOIN ACTL.EXP_CONT_ALLOT ECA ON ECAD.ALLOT_ID = ECA.ALLOT_ID
          JOIN ACTL.EXPORT_BOOKING EB ON ECA.BOOKING_ID = EB.BOOKING_ID
          LEFT JOIN ACTL.PORT_MASTER PMD ON EB.POL = PMD.PORT_ID
          LEFT JOIN ACTL.EXP_CUSTOMS_EXAM_JO CS ON CS.MTY_CONT_ID = ECAD.MTY_CONT_ID
          LEFT JOIN ACTL.EXP_FACTORY_CLP EEE ON EB.BOOKING_ID = EEE.BOOKING_ID AND EEE.MTY_CONT_ID = ECAD.MTY_CONT_ID
          WHERE (CS.EXAM_DATE >= SYSDATE - " + days + @" OR EEE.CREATED_ON >= SYSDATE - " + days + @" OR ECA.ALLOT_DATE >= SYSDATE - " + days + @")
            AND NVL(CS.CUSTOM_SEAL, NVL(EEE.CUSTOM_SEAL, ECAD.CUSTOM_SEAL)) IS NOT NULL " +
            modeFilter +
        ") WHERE RN = 1 ORDER BY SORT_DT DESC, MTY_CONT_ID DESC";

        var list = new List<ContainerRow>();
        var map = new Dictionary<long, ContainerRow>();

        using (var cmd = new OracleCommand(sql, conn))
        using (var rs = cmd.ExecuteReader()) {
            while (rs.Read()) {
                var c = new ContainerRow {
                    MtyContId = Convert.ToInt64(rs["MTY_CONT_ID"]),
                    ContNo = rs["CONT_NO"].ToString(),
                    ContSize = Convert.ToInt32(rs["CONT_SIZE"]),
                    SealNo = rs["SEAL_NO"].ToString(),
                    TptMode = rs["TPT_MODE"].ToString(),
                    PortRef = rs["PORT_REF"].ToString(),
                    PortName = rs["PORT_NAME"].ToString(),
                    DisplayDt = rs["DISPLAY_DT"].ToString(),
                    EventDt = rs["EVENT_DT"].ToString()
                };
                list.Add(c);
                map[c.MtyContId] = c;
            }
        }

        if (list.Count == 0) return list;

        var ids = map.Keys.ToList();
        for (int i = 0; i < ids.Count; i += 400) {
            var sub = ids.Skip(i).Take(400).Select(x => x.ToString());
            string inClause = string.Join(",", sub);
            string sqlSbs = @"SELECT MTY_CONT_ID, EXP_DOC_ID, SB_NO, SB_DATE, PACKETS, MCINPCIN, HAS_PCIN, EXPORTER, LEO_POL FROM (
              SELECT L.MTY_CONT_ID, SBD.EXP_DOC_ID, SBD.SB_NO, TO_CHAR(SBD.SB_DATE,'YYYYMMDD') as SB_DATE,
                     NVL(SBD.PACKETS, 0) as PACKETS, NVL(LEO.MCINPCIN, '26PCEG' || SBD.SB_NO) as MCINPCIN,
                     CASE WHEN LEO.MCINPCIN IS NOT NULL THEN 1 ELSE 0 END as HAS_PCIN,
                     NVL(SBD.EXPORTER, '') as EXPORTER, LEO.POL as LEO_POL,
                     ROW_NUMBER() OVER (PARTITION BY L.MTY_CONT_ID, SBD.EXP_DOC_ID ORDER BY LEO.LEO_DATE DESC NULLS LAST) as RN
              FROM (
                SELECT MTY_CONT_ID, EXP_DOC_ID FROM ACTL.EXP_WH_STU_CONT WHERE MTY_CONT_ID IN (" + inClause + @")
                UNION
                SELECT MTY_CONT_ID, EXP_DOC_ID FROM ACTL.EXP_FACTORY_CLP_DTLS WHERE MTY_CONT_ID IN (" + inClause + @")
              ) L
              JOIN ACTL.SHIPPING_BILL_DTLS SBD ON L.EXP_DOC_ID = SBD.EXP_DOC_ID
              LEFT JOIN ACTL.LEO_MSG_CHCOEO4 LEO ON SBD.SB_NO = LEO.SB_NO
            ) WHERE RN = 1 ORDER BY MTY_CONT_ID, EXP_DOC_ID";

            using (var cmd = new OracleCommand(sqlSbs, conn))
            using (var rs = cmd.ExecuteReader()) {
                while (rs.Read()) {
                    long mtyId = Convert.ToInt64(rs["MTY_CONT_ID"]);
                    ContainerRow c;
                    if (map.TryGetValue(mtyId, out c)) {
                        var sb = new SbRow {
                            ExpDocId = Convert.ToInt64(rs["EXP_DOC_ID"]),
                            SbNo = rs["SB_NO"].ToString(),
                            SbDate = rs["SB_DATE"].ToString(),
                            Packets = Convert.ToInt32(rs["PACKETS"]),
                            Mcin = rs["MCINPCIN"].ToString(),
                            HasPcin = Convert.ToInt32(rs["HAS_PCIN"]) == 1,
                            Exporter = rs["EXPORTER"].ToString(),
                            LeoPol = rs["LEO_POL"] == DBNull.Value ? "" : rs["LEO_POL"].ToString()
                        };
                        if (string.IsNullOrEmpty(c.PortRef) && !string.IsNullOrEmpty(sb.LeoPol)) c.PortRef = sb.LeoPol;
                        c.Sbs.Add(sb);
                    }
                }
            }
        }

        list.RemoveAll(c => c.Sbs.Count == 0);
        var docContCount = new Dictionary<long, int>();
        foreach (var c in list) {
            foreach (var s in c.Sbs) {
                docContCount[s.ExpDocId] = docContCount.ContainsKey(s.ExpDocId) ? docContCount[s.ExpDocId] + 1 : 1;
            }
        }
        foreach (var c in list) {
            foreach (var s in c.Sbs) {
                s.SbContCount = docContCount.ContainsKey(s.ExpDocId) ? docContCount[s.ExpDocId] : 1;
            }
        }
        return list;
    }

    private string FetchSfList(int days, string mode) {
        string curDate = DateTime.Now.ToString("yyyyMMdd");
        var rowsOut = new List<object>();
        using (var conn = new OracleConnection(DB_CONN)) {
            conn.Open();
            var rows = QueryContainers(conn, days, mode);
            foreach (var c in rows) {
                string idStr = c.MtyContId.ToString();
                string dlInfo; SfDownloaded.TryGetValue(idStr, out dlInfo);
                string doneInfo; SfDone.TryGetValue(idStr, out doneInfo);
                string fileName = "F_CUCHE01_SF_INFBD6ACTLEDI_" + c.MtyContId + "_" + curDate + "_DEC.json";
                foreach (var s in c.Sbs) {
                    rowsOut.Add(new {
                        mtyContId = c.MtyContId,
                        expDocId = s.ExpDocId,
                        contNo = c.ContNo,
                        contSize = c.ContSize,
                        sealNo = c.SealNo,
                        tptMode = c.TptMode,
                        portRef = c.PortRef,
                        displayDt = c.DisplayDt,
                        sbCount = c.Sbs.Count,
                        sbContCount = s.SbContCount,
                        hasPcin = s.HasPcin,
                        sbNo = s.SbNo,
                        sbDate = s.SbDate,
                        mcin = s.Mcin,
                        packets = s.Packets,
                        fileName = fileName,
                        sfDownloaded = dlInfo != null,
                        sfDone = doneInfo != null,
                        asrDone = AsrDownloaded.ContainsKey(c.MtyContId + "_" + s.ExpDocId),
                        downloadedAt = dlInfo != null ? dlInfo.Split('|')[0] : ""
                    });
                }
            }
        }
        var ser = new JavaScriptSerializer { MaxJsonLength = int.MaxValue };
        return ser.Serialize(new { rows = rowsOut });
    }

    private string FetchAsrList(int days, string mode, string filter) {
        string curDate = DateTime.Now.ToString("yyyyMMdd");
        var rowsOut = new List<object>();
        using (var conn = new OracleConnection(DB_CONN)) {
            conn.Open();
            var rows = QueryContainers(conn, days, mode);
            foreach (var c in rows) {
                bool isSfDone = SfDone.ContainsKey(c.MtyContId.ToString());
                if (string.Equals(filter, "SF_DONE", StringComparison.OrdinalIgnoreCase) && !isSfDone) continue;

                bool isSingle = (c.Sbs.Count == 1);
                string loadStatus = isSingle ? "F" : "P";
                string sender = string.Equals(c.TptMode, "R", StringComparison.OrdinalIgnoreCase) ? "JKTICTOEDI" : "INFBD6ACTLEDI";

                foreach (var s in c.Sbs) {
                    if (!s.HasPcin) continue;
                    long jobNo = isSingle ? c.MtyContId : s.ExpDocId;
                    string fileName = "F_TRCHE02_ASR_" + sender + "_" + jobNo + "_" + curDate + "_DEC.json";
                    string dlInfo; AsrDownloaded.TryGetValue(c.MtyContId + "_" + s.ExpDocId, out dlInfo);
                    rowsOut.Add(new {
                        mtyContId = c.MtyContId,
                        expDocId = s.ExpDocId,
                        jobNo = jobNo,
                        contNo = c.ContNo,
                        contSize = c.ContSize,
                        sealNo = c.SealNo,
                        tptMode = c.TptMode,
                        portRef = c.PortRef,
                        displayDt = c.DisplayDt,
                        sbNo = s.SbNo,
                        sbDate = s.SbDate,
                        packets = s.Packets,
                        sbContCount = s.SbContCount,
                        hasPcin = s.HasPcin,
                        exporter = s.Exporter,
                        mcin = s.Mcin,
                        sbCount = c.Sbs.Count,
                        loadStatus = loadStatus,
                        sfDone = isSfDone,
                        fileName = fileName,
                        asrDownloaded = dlInfo != null,
                        downloadedAt = dlInfo != null ? dlInfo.Split('|')[0] : ""
                    });
                }
            }
        }
        var ser = new JavaScriptSerializer { MaxJsonLength = int.MaxValue };
        return ser.Serialize(new { rows = rowsOut });
    }

    private string[] BuildSfJson(long mtyContId) {
        string curDate = DateTime.Now.ToString("yyyyMMdd");
        string curTime = "T" + DateTime.Now.ToString("HH:mm");
        using (var conn = new OracleConnection(DB_CONN)) {
            conn.Open();
            ContainerRow c = LoadSingleContainer(conn, mtyContId);
            if (c == null) throw new Exception("Container not found: " + mtyContId);
            string isoSize = (c.ContSize == 20) ? "2200" : "4400";
            int totalPkts = c.Sbs.Sum(x => x.Packets);
            string loadStatus = (c.Sbs.Count == 1) ? "F" : "P";
            string fileName = "F_CUCHE01_SF_INFBD6ACTLEDI_" + mtyContId + "_" + curDate + "_DEC.json";

            var sb = new StringBuilder();
            sb.Append("{\n");
            sb.Append("  \"headerField\": {\n");
            sb.Append("    \"indicator\": \"P\",\n");
            sb.Append("    \"messageID\": \"CUCHE01\",\n");
            sb.Append("    \"sequenceOrControlNumber\": ").Append(mtyContId).Append(",\n");
            sb.Append("    \"date\": \"").Append(curDate).Append("\",\n");
            sb.Append("    \"time\": \"").Append(curTime).Append("\",\n");
            sb.Append("    \"reportingEvent\": \"SF\",\n");
            sb.Append("    \"senderID\": \"INFBD6ACTLEDI\",\n");
            sb.Append("    \"receiverID\": \"INFBD6\",\n");
            sb.Append("    \"versionNo\": \"1.0\"\n");
            sb.Append("  },\n");
            sb.Append("  \"master\": {\n");
            sb.Append("    \"declaration\": {\n");
            sb.Append("      \"messageType\": \"F\",\n");
            sb.Append("      \"portOfReporting\": \"INFBD6\",\n");
            sb.Append("      \"jobNo\": ").Append(mtyContId).Append(",\n");
            sb.Append("      \"jobDate\": \"").Append(curDate).Append("\",\n");
            sb.Append("      \"reportingEvent\": \"SF\"\n");
            sb.Append("    },\n");
            sb.Append("    \"location\": {\n");
            sb.Append("      \"reportingPartyType\": \"C\",\n");
            sb.Append("      \"reportingPartyCode\": \"AAACA4228K\",\n");
            sb.Append("      \"reportingLocationCode\": \"INFBD6ACT1\",\n");
            sb.Append("      \"reportingLocationName\": \"INFBD6ACT1\",\n");
            sb.Append("      \"authorisedPersonPAN\": \"ADKPG9702G\"\n");
            sb.Append("    },\n");
            sb.Append("    \"cargoContainer\": [\n");
            sb.Append("      {\n");
            sb.Append("        \"messageType\": \"F\",\n");
            sb.Append("        \"equipmentSequenceNo\": 1,\n");
            sb.Append("        \"equipmentID\": \"").Append(c.ContNo).Append("\",\n");
            sb.Append("        \"equipmentType\": \"CN\",\n");
            sb.Append("        \"equipmentSize\": \"").Append(isoSize).Append("\",\n");
            sb.Append("        \"equipmentLoadStatus\": \"FCL\",\n");
            sb.Append("        \"finalDestinationLocation\": \"").Append(c.PortRef).Append("ACS1\",\n");
            sb.Append("        \"eventDate\": \"").Append(c.EventDt).Append("\",\n");
            sb.Append("        \"equipmentSealType\": \"BTSL\",\n");
            sb.Append("        \"equipmentSealNumber\": \"").Append(c.SealNo).Append("\",\n");
            sb.Append("        \"equipmentStatus\": \"94\",\n");
            sb.Append("        \"equipmentQuantity\": ").Append(totalPkts).Append(",\n");
            sb.Append("        \"equipmentQUC\": \"PKG\",\n");
            sb.Append("        \"cargoDetails\": [\n");
            for (int i = 0; i < c.Sbs.Count; i++) {
                var s = c.Sbs[i];
                if (i > 0) sb.Append(",\n");
                sb.Append("          {\n");
                sb.Append("            \"messageType\": \"F\",\n");
                sb.Append("            \"cargoSequenceNo\": ").Append(i + 1).Append(",\n");
                sb.Append("            \"documentType\": \"ESB\",\n");
                sb.Append("            \"documentSite\": \"INFBD6\",\n");
                sb.Append("            \"documentNumber\": \"").Append(s.SbNo).Append("\",\n");
                sb.Append("            \"documentDate\": \"").Append(s.SbDate).Append("\",\n");
                sb.Append("            \"shipmentLoadStatus\": \"").Append(loadStatus).Append("\",\n");
                sb.Append("            \"packageType\": \"P\",\n");
                sb.Append("            \"quantity\": ").Append(s.Packets).Append(",\n");
                sb.Append("            \"packetsFrom\": 1,\n");
                sb.Append("            \"packetsTo\": ").Append(s.Packets).Append(",\n");
                sb.Append("            \"packUQC\": \"PKG\",\n");
                sb.Append("            \"mcinPcin\": \"").Append(s.Mcin).Append("\"\n");
                sb.Append("          }");
            }
            sb.Append("\n        ]\n      }\n    ]\n  }\n}\n");
            return new string[] { fileName, sb.ToString() };
        }
    }

    private string[] BuildAsrJson(long mtyContId, long expDocId) {
        string curDate = DateTime.Now.ToString("yyyyMMdd");
        string curTime = "T" + DateTime.Now.ToString("HH:mm");
        using (var conn = new OracleConnection(DB_CONN)) {
            conn.Open();
            ContainerRow c = LoadSingleContainer(conn, mtyContId);
            if (c == null) throw new Exception("Container not found: " + mtyContId);
            SbRow targetSb = c.Sbs.FirstOrDefault(x => x.ExpDocId == expDocId);
            if (targetSb == null) throw new Exception("SB not found: " + expDocId);

            bool isSingle = (c.Sbs.Count == 1);
            string shpLoadStatus = isSingle ? "F" : "P";
            long jobNo = isSingle ? mtyContId : expDocId;
            bool isRail = string.Equals(c.TptMode, "R", StringComparison.OrdinalIgnoreCase);
            string senderId = isRail ? "JKTICTOEDI" : "INFBD6ACTLEDI";
            string personPan = isRail ? "FIYPS8268B" : "ADKPG9702G";
            string isoSize = (c.ContSize == 20) ? "2210" : "4400";
            string fileName = "F_TRCHE02_ASR_" + senderId + "_" + jobNo + "_" + curDate + "_DEC.json";

            string json = "{\n" +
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
                    "        \"documentNo\": " + targetSb.SbNo + ",\n" +
                    "        \"documentDate\": \"" + targetSb.SbDate + "\",\n" +
                    "        \"shipmentLoadStatus\": \"" + shpLoadStatus + "\",\n" +
                    "        \"packageType\": \"P\",\n" +
                    "        \"quantity\": " + targetSb.Packets + ",\n" +
                    "        \"MCINPCIN\": \"" + targetSb.Mcin + "\",\n" +
                    "        \"cargoContainer\": [\n" +
                    "          {\n" +
                    "            \"messageType\": \"F\",\n" +
                    "            \"equipmentSequenceNo\": 1,\n" +
                    "            \"equipmentID\": \"" + c.ContNo + "\",\n" +
                    "            \"equipmentType\": \"CN\",\n" +
                    "            \"equipmentSize\": \"" + isoSize + "\",\n" +
                    "            \"equipmentLoadStatus\": \"FCL\",\n" +
                    "            \"finalDestinationLocation\": \"" + c.PortRef + "ACS1\",\n" +
                    "            \"eventDate\": \"" + c.EventDt + "\",\n" +
                    "            \"equipmentSealType\": \"BTSL\",\n" +
                    "            \"equipmentSealNumber\": \"" + c.SealNo + "\",\n" +
                    "            \"equipmentStatus\": \"94\",\n" +
                    "            \"equipmentQuantity\": " + targetSb.Packets + ",\n" +
                    "            \"equipmentQUC\": \"PKG\"\n" +
                    "          }\n" +
                    "        ],\n" +
                    "        \"cargoItnry\": [\n" +
                    "          {\n" +
                    "            \"prtOfCallSeqNmbr\": 1,\n" +
                    "            \"prtOfCallCdd\": \"" + c.PortRef + "\",\n" +
                    "            \"prtOfCallName\": \"" + c.PortName + "\",\n" +
                    "            \"nxtPrtOfCallCdd\": \"" + c.PortRef + "\",\n" +
                    "            \"nxtPrtOfCallName\": \"" + c.PortName + "\",\n" +
                    "            \"modeOfTrnsprt\": \"1\"\n" +
                    "          }\n" +
                    "        ]\n" +
                    "      }\n" +
                    "    ]\n" +
                    "  }\n" +
                    "}\n";
            return new string[] { fileName, json };
        }
    }

    private ContainerRow LoadSingleContainer(OracleConnection conn, long mtyContId) {
        string sql = @"SELECT ECAD.MTY_CONT_ID, ECAD.CONT_NO, ECAD.CONT_SIZE,
                NVL(CS.CUSTOM_SEAL, NVL(EEE.CUSTOM_SEAL, ECAD.CUSTOM_SEAL)) as SEAL_NO,
                NVL(CS.TPT_MODE, NVL(EEE.TPT_MODE, NVL(EB.TPT_MODE, 'O'))) as TPT_MODE,
                NVL(PMD.EXP_CUST_REF, 'INMUN1') as PORT_REF,
                NVL(PMD.PORT_NAME, 'Mundra') as PORT_NAME,
                NVL(TO_CHAR(CS.EXAM_DATE, 'YYYYMMDD""T""HH24:MI'),
                    NVL(TO_CHAR(EEE.CREATED_ON, 'YYYYMMDD""T""HH24:MI'), TO_CHAR(SYSDATE, 'YYYYMMDD""T""HH24:MI'))) as EVENT_DT
                FROM ACTL.EXP_CONT_ALLOT_DTLS ECAD
                JOIN ACTL.EXP_CONT_ALLOT ECA ON ECAD.ALLOT_ID = ECA.ALLOT_ID
                JOIN ACTL.EXPORT_BOOKING EB ON ECA.BOOKING_ID = EB.BOOKING_ID
                LEFT JOIN ACTL.PORT_MASTER PMD ON EB.POL = PMD.PORT_ID
                LEFT JOIN ACTL.EXP_CUSTOMS_EXAM_JO CS ON CS.MTY_CONT_ID = ECAD.MTY_CONT_ID
                LEFT JOIN ACTL.EXP_FACTORY_CLP EEE ON EB.BOOKING_ID = EEE.BOOKING_ID AND EEE.MTY_CONT_ID = ECAD.MTY_CONT_ID
                WHERE ECAD.MTY_CONT_ID = " + mtyContId + " AND ROWNUM = 1";
        ContainerRow c = null;
        using (var cmd = new OracleCommand(sql, conn))
        using (var rs = cmd.ExecuteReader()) {
            if (rs.Read()) {
                c = new ContainerRow {
                    MtyContId = Convert.ToInt64(rs["MTY_CONT_ID"]),
                    ContNo = rs["CONT_NO"].ToString(),
                    ContSize = Convert.ToInt32(rs["CONT_SIZE"]),
                    SealNo = rs["SEAL_NO"].ToString(),
                    TptMode = rs["TPT_MODE"].ToString(),
                    PortRef = rs["PORT_REF"].ToString(),
                    PortName = rs["PORT_NAME"].ToString(),
                    EventDt = rs["EVENT_DT"].ToString()
                };
            }
        }
        if (c == null) return null;

        string sqlSbs = @"SELECT EXP_DOC_ID, SB_NO, SB_DATE, PACKETS, MCINPCIN FROM (
          SELECT SBD.EXP_DOC_ID, SBD.SB_NO, TO_CHAR(SBD.SB_DATE,'YYYYMMDD') as SB_DATE, SBD.PACKETS,
                 NVL(LEO.MCINPCIN, '26PCEG' || SBD.SB_NO) as MCINPCIN,
                 ROW_NUMBER() OVER (PARTITION BY SBD.EXP_DOC_ID ORDER BY LEO.LEO_DATE DESC NULLS LAST) as RN
          FROM ACTL.SHIPPING_BILL_DTLS SBD
          LEFT JOIN ACTL.LEO_MSG_CHCOEO4 LEO ON SBD.SB_NO = LEO.SB_NO
          WHERE SBD.EXP_DOC_ID IN (
            SELECT EXP_DOC_ID FROM ACTL.EXP_WH_STU_CONT WHERE MTY_CONT_ID = " + mtyContId + @"
            UNION
            SELECT EXP_DOC_ID FROM ACTL.EXP_FACTORY_CLP_DTLS WHERE MTY_CONT_ID = " + mtyContId + @"
          )
        ) WHERE RN = 1 ORDER BY EXP_DOC_ID";

        using (var cmd = new OracleCommand(sqlSbs, conn))
        using (var rs = cmd.ExecuteReader()) {
            while (rs.Read()) {
                c.Sbs.Add(new SbRow {
                    ExpDocId = Convert.ToInt64(rs["EXP_DOC_ID"]),
                    SbNo = rs["SB_NO"].ToString(),
                    SbDate = rs["SB_DATE"].ToString(),
                    Packets = Convert.ToInt32(rs["PACKETS"]),
                    Mcin = rs["MCINPCIN"].ToString()
                });
            }
        }
        return c;
    }

    private void EnsureStateLoaded(HttpContext ctx) {
        if (_stateLoaded) return;
        lock (_stateLock) {
            if (_stateLoaded) return;
            string path = ctx.Server.MapPath("~/App_Data/portal_state.db");
            if (File.Exists(path)) {
                foreach (var line in File.ReadAllLines(path)) {
                    var p = line.Split(new[] { '\t' }, 3);
                    if (p.Length < 3) continue;
                    if (p[0] == "SF_DL") SfDownloaded[p[1]] = p[2];
                    else if (p[0] == "SF_DONE") SfDone[p[1]] = p[2];
                    else if (p[0] == "ASR_DL") AsrDownloaded[p[1]] = p[2];
                }
            }
            _stateLoaded = true;
        }
    }

    private void SaveState(HttpContext ctx) {
        lock (_stateLock) {
            string dir = ctx.Server.MapPath("~/App_Data");
            if (!Directory.Exists(dir)) Directory.CreateDirectory(dir);
            string path = Path.Combine(dir, "portal_state.db");
            var lines = new List<string>();
            foreach (var kv in SfDownloaded) lines.Add("SF_DL\t" + kv.Key + "\t" + kv.Value);
            foreach (var kv in SfDone) lines.Add("SF_DONE\t" + kv.Key + "\t" + kv.Value);
            foreach (var kv in AsrDownloaded) lines.Add("ASR_DL\t" + kv.Key + "\t" + kv.Value);
            File.WriteAllLines(path, lines);
        }
    }

    private void SendJson(HttpContext ctx, int code, string json) {
        ctx.Response.StatusCode = code;
        ctx.Response.ContentType = "application/json; charset=utf-8";
        ctx.Response.Write(json);
    }

    private void SendDownload(HttpContext ctx, string fileName, string content) {
        ctx.Response.StatusCode = 200;
        ctx.Response.ContentType = "application/json; charset=utf-8";
        ctx.Response.AddHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
        ctx.Response.Write(content);
    }

    private int ParseInt(string s, int def) { int v; return int.TryParse(s, out v) ? v : def; }
    private string Esc(string s) { return string.IsNullOrEmpty(s) ? "" : s.Replace("\\", "\\\\").Replace("\"", "\\\"").Replace("\r", " ").Replace("\n", " "); }
}
