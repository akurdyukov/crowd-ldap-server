@echo off
rem Starts the server from the project folder. Build it first with: mvn package
cd /d "%~dp0"
java.exe -Duser.language=en -Duser.country=US %JAVA_OPTS% -jar target\crowd-ldap-server.jar
