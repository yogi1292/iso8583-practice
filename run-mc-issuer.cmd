@echo off
rem Starts the database-backed issuer host (port 8583).
cd /d "%~dp0"
mvn -q compile exec:java -Dexec.mainClass=practice.iso.McIssuer -Dexec.args="%*"
