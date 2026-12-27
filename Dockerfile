# Tests run in CI before this build.
FROM --platform=$BUILDPLATFORM docker.io/library/maven:3-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml LICENSE.txt NOTICE.txt ./
COPY src src
RUN mvn -B -ntp package -DskipTests && mkdir -p /out/work

# No RUN below: the arm64 image is then built without emulation.
FROM docker.io/library/eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/crowd-ldap-server.jar ./
COPY --from=build --chown=10001:10001 /out/work ./work
COPY etc ./etc
USER 10001
EXPOSE 10389
ENTRYPOINT ["java", "-Duser.language=en", "-Duser.country=US", "-jar", "/app/crowd-ldap-server.jar"]
