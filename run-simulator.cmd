@echo off
rem Starts the web simulator and opens it in the browser. Needs no other window: it runs its own network and issuer.
cd /d "%~dp0"
mvn -q compile exec:java -Dexec.mainClass=practice.iso.SimWeb -Dexec.args="%*"
