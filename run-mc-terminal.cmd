@echo off
rem Starts the POS, ATM and ECOM terminal menu.
cd /d "%~dp0"
mvn -q compile exec:java -Dexec.mainClass=practice.iso.McTerminal -Dexec.args="%*"
