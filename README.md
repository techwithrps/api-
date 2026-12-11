# SCMTR Live Filing Portal (SF & ASR Desk)

Role-based web portal connected live to Oracle Cloud (`SPJLIVE` / `ACTL`) for generating Indian Customs ICEGATE SCMTR **SF (`CUCHE01`)** and **ASR (`TRCHE02`)** JSON files.

## Quick Start (Windows / IIS Server)

1. **Clone Repo:**
   ```bat
   git clone https://github.com/techwithrps/api-.git C:\scmtr-portal
   cd C:\scmtr-portal
   ```
2. **Run Portal:**
   ```bat
   start_portal.bat
   ```
   *(Runs on `http://localhost:8090` — or set `PORT` environment variable)*
3. **IIS Reverse Proxy (Optional):**
   * Enable IIS **ARR (Application Request Routing)** + **URL Rewrite**
   * Proxy requests from your IIS site to `http://localhost:8090`
   * Or open port `8090` in Windows Firewall.

## Quick Start (Mac / Linux)
```bash
./start_portal.sh
```

## Logins
* **SF User:** `sf_user` / `sf123`
* **ASR User:** `asr_user` / `asr123`
* **Admin:** `admin` / `admin123`
