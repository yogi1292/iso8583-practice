@echo off
rem Starts the practice card network (port 8600). Start the issuer first, or leave it down to see stand-in.
cd /d "%~dp0"
mvn -q compile exec:java -Dexec.mainClass=practice.iso.McNetwork -Dexec.args="%*"
