@echo off
cd /d "%~dp0"
javac -cp "lib\ojdbc11.jar" ScmtrPortalServer.java
if %errorlevel% neq 0 exit /b %errorlevel%
java -cp ".;lib\ojdbc11.jar" ScmtrPortalServer
