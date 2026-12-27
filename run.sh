#!/bin/sh
# Starts the server from the project folder. Build it first with: mvn package
cd "$(dirname "$0")" || exit 1
exec java -Duser.language=en -Duser.country=US $JAVA_OPTS -jar target/crowd-ldap-server.jar
