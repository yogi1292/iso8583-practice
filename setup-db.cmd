@echo off
rem Creates the tables and loads reference data and test cards. "setup-db reset" drops this project's tables first.
cd /d "%~dp0"
mvn -q compile exec:java -Dexec.mainClass=practice.iso.McSetup -Dexec.args="%*"
