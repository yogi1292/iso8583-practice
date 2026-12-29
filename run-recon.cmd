@echo off
rem Runs end-of-day reconciliation on the output folder. Optional arguments: folder (default output) and date yyyymmdd (default today).
cd /d "%~dp0"
mvn -q compile exec:java -Dexec.mainClass=practice.iso.Reconciliation -Dexec.args="%*"
