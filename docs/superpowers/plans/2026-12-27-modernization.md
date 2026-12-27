# Crowd LDAP Server Modernization Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the project build and run on Java 21 with supported libraries, cover its LDAP behaviour with tests, and publish a container image to GHCR from GitHub Actions.

**Architecture:** Keep ApacheDS as the LDAP server and port the three main classes to its AM27 API. Tests start the real LDAP listener on a free port, use the UnboundID SDK as the client, and put a Mockito `CrowdClient` behind it; one test uses WireMock to exercise the real Crowd REST client. A multi-stage Docker build produces a non-root image.

**Tech Stack:** Java 21, Maven, ApacheDS 2.0.0.AM27, Crowd REST client 5.2.11 (8.0.0 through a profile), Guava cache, Logback, JUnit, GitHub Actions, GHCR.

**Spec:** There is no separate design document. The decisions and evidence below are the spec.

## Decisions

| Decision | Choice | Why |
|---|---|---|
| LDAP engine | Stay on ApacheDS | A port. UnboundID SDK is released more often, but means rewriting the server layer. |
| Java | 21 LTS | Installed locally. Java 25 has not been tried. |
| Crowd client | 5.2.11 by default; Maven profile `crowd-next` uses 8.0.0 | The server runs 5.2.4 and will move to the latest version soon. CI tests both. Client 8.0.0 only runs on Java 25, so that switch also moves the image to Java 25; 7.2.7 still runs on 21. |
| Cache | Guava, 60 s default expiry | Guava already arrives with the Crowd client. ApacheDS bundles its own Caffeine classes, which would clash. |
| Published artifact | Container image only | No Maven package or GitHub Release. |

## Evidence (scratch builds, 2026-12-27)

- The current code does not build: `atlassian-crowd-2.9.1.pom` is published with `<packaging>txt</packaging>`, so the client's dependencies do not resolve.
- With AM27, compile errors are limited to ApacheDS API changes and a missing `commons-io` dependency.
- AM27 renders filters with attribute names and as-typed values (`(cn=...)`), not OIDs (`2.5.4.3=...`). `filterMemberOf` and `getSearchedMember` parse the OID form, so they would **compile but stop matching**.
- `apacheds-all` AM27 bundles SLF4J 1.7 API classes, with no log binding.
- Not yet verified: that ApacheDS AM27 starts and serves on Java 21. Task 2 is the first proof. If it fails there, stop and revisit the engine decision.

## Global Constraints

- `maven.compiler.release` is `21`; Maven 3.9 or newer.
- Existing keys in `etc/*.properties` and the variables `CROWD_APP_NAME`, `CROWD_APP_PW`, `CROWD_APP_URL`, `CROWD_URL` keep working.
- The LDAP tree stays the same: `dc=crowd`, `ou=users,dc=crowd`, `ou=groups,dc=crowd`; users are `uid=<name>`. Groups found by search keep their `uid=<name>,ou=groups,dc=crowd` DN, although `memberOf` values use `cn=<name>`.
- The server stays read-only, and anonymous access stays off.
- No credentials or real hostnames in the image or repo. Passwords never appear in logs or process arguments.
- Image name: `ghcr.io/akurdyukov/crowd-ldap-server`. Work happens on branch `modernize`.
- On a machine whose Maven settings point to an unreachable mirror, add `-s <file containing only "<settings/>">`.

## Review Focus

1. A user with no `uidNumber`, no `gidNumber` and `memberOf` emulation off: is returned normally. Today `createUserEntry` hits a null pointer. (Task 3)
2. A user removed from a Crowd group: loses `memberOf` once the cache expires. (Task 4)
3. Many clients searching at once: no errors or corrupt results. Today's cache is an unsynchronised map. (Task 4)
4. Crowd going down after startup: binds are refused, and recover without a restart. (Task 5)
5. A name with an LDAP special character, such as the group `Dev, Ops`: gives a valid escaped DN. Today `String.format` builds a broken one. (Task 3)

## File Structure

All Java paths are under `src/main/java/net/wimpi/crowd/ldap/`.

| File | Responsibility |
|---|---|
| `pom.xml` | Dependencies, Java 21, shaded jar |
| `CrowdLDAPServer.java` | Server lifecycle and `main` |
| `ServerConfig.java` (new) | Load and merge configuration |
| `CrowdAuthenticator.java` | Bind through Crowd |
| `CrowdPartition.java` | Serve LDAP searches from Crowd |
| `CrowdNames.java` (new) | Build and read DNs |
| `util/LRUCacheMap.java`, `util/CacheMapExpelHandler.java` | Deleted in Task 4 |
| `Dockerfile`, `.dockerignore` (new) | Image; replaces `docker/` |
| `.github/workflows/ci.yml`, `.github/dependabot.yml` (new) | Build, publish, updates |

---

### Task 1: Compile on Java 21 with current libraries

**Files:**
- Modify: `pom.xml`, `CrowdLDAPServer.java`, `CrowdAuthenticator.java`, `CrowdPartition.java`

**Interfaces:**
- Produces: `target/crowd-ldap-server.jar` (runnable, fixed name through `<finalName>`).

- [ ] **Step 1: Confirm the starting failure**

Run: `mvn -B -ntp compile`
Expected: FAIL, `package com.atlassian.crowd.service.client does not exist`

- [ ] **Step 2: Update `pom.xml`**

Project version `3.0.0-SNAPSHOT`. Set each version as a property.

| Dependency | Version | Scope |
|---|---|---|
| `org.slf4j:slf4j-api` (declare **first**, so it precedes the copy inside `apacheds-all`) | 2.0.20 | compile |
| `org.apache.directory.server:apacheds-all` | 2.0.0.AM27 | compile |
| `com.atlassian.crowd:crowd-integration-client-rest` | `${crowd.version}`: 5.2.11 | compile |
| `commons-io:commons-io` | 2.22.0 | compile |
| `org.jetbrains:annotations` (replaces `annotations-java5`) | 26.1.0 | provided |
| `ch.qos.logback:logback-classic` | 1.6.10 | runtime |
| `org.glassfish.jaxb:jaxb-runtime` (the Crowd client leaves JAXB to us) | `${jaxb.version}`: 2.3.9 | runtime |
| `org.junit.jupiter:junit-jupiter` | 6.1.3 | test |
| `org.assertj:assertj-core` | 3.27.7 | test |
| `org.mockito:mockito-core` | 5.25.0 | test |
| `com.unboundid:unboundid-ldapsdk` | 7.0.7 | test |
| `org.wiremock:wiremock-standalone` | 3.13.3 | test |

Remove `slf4j-log4j12`. Keep `commons-logging`. Plugins: compiler 3.16.0, surefire 3.7.0, shade 3.6.2, enforcer 3.8.0 (require Java 21+ and Maven 3.9+). Repository URL: `https://packages.atlassian.com/maven-public/`.

Add a profile `crowd-next` that sets `crowd.version` to 8.0.0 and `jaxb.version` to 4.0.10. Crowd 5.x clients use `javax.xml.bind` (JAXB 2.3); 6.x and later use `jakarta.xml.bind` (JAXB 4), so the two properties always change together.

In the shade plugin keep the current filters and transformers, add `ServicesResourceTransformer`, and exclude `org/slf4j/**` from `org.apache.directory.server:apacheds-all`.

- [ ] **Step 3: Port to the AM27 API**

- `CrowdAuthenticator.authenticate(BindOperationContext) throws LdapException`; every failure throws `LdapAuthenticationException`.
- Replace `rdn.getNormValue()` with `rdn.getAva().getValue().getNormalized()`.
- In `CrowdPartition`, remove `setCacheService` and the `CacheService` import, and use these signatures:

```java
public PartitionReadTxn beginReadTransaction()    // new PartitionReadTxn()
public PartitionWriteTxn beginWriteTransaction()  // throws UnsupportedOperationException
public void destroy(PartitionTxn txn) throws LdapException
public void dumpIndex(PartitionTxn txn, OutputStream out, String name) throws IOException
public String getContextCsn(PartitionTxn txn)
public void saveContextCsn(PartitionTxn txn) throws LdapException
public Subordinates getSubordinates(PartitionTxn txn, Entry entry) throws LdapException
```

- In `main`, remove the `PropertyConfigurator` block and the log4j import. Task 6 adds the Logback configuration; until then Logback's defaults apply.

- [ ] **Step 4: Build**

Run: `mvn -B -ntp clean package && ls target/crowd-ldap-server.jar`
Expected: `BUILD SUCCESS`, and the jar is listed

Run: `mvn -B -ntp clean package -Pcrowd-next`
Expected: `BUILD SUCCESS`

- [ ] **Step 5: Commit**

```bash
git add pom.xml src
git commit -m "build: move to Java 21, ApacheDS AM27 and Crowd client 5.2.11"
```

---

### Task 2: LDAP test harness, binds and basic searches

**Files:**
- Modify: `CrowdLDAPServer.java`
- Create: `src/test/java/net/wimpi/crowd/ldap/LdapTestServer.java`
- Test: `src/test/java/net/wimpi/crowd/ldap/BindAndSearchTest.java`

**Interfaces:**
- Produces:
  - `CrowdLDAPServer(File workDir, Properties serverConfig, CrowdClient crowdClient) throws Exception`
  - `void start() throws Exception` and `void stop() throws Exception` (`stop` shuts down the listener and the directory service)
  - `LdapTestServer implements AutoCloseable`: `static LdapTestServer start(CrowdClient crowd, Map<String,String> config)`, `LDAPConnection connect()`, `LDAPConnection bindAs(String user, String password)`. It uses a free port and a temporary work directory.

- [ ] **Step 1: Write the failing tests**

The mock Crowd has user `alice` (password `secret`, display name `Alice Smith`, mail `alice@example.com`, `uidNumber` 1001, `gidNumber` 100) and group `dev` containing `alice`.

```java
@Test void validPasswordBinds()          // bindAs("alice", "secret").isConnected() is true
@Test void wrongPasswordIsRefused()      // LDAPException, ResultCode.INVALID_CREDENTIALS
@Test void emptyPasswordIsRefused()      // LDAPException; verify(crowd, never()).authenticateUser(any(), any())
@Test void anonymousSearchIsRefused()    // LDAPException from connect().search(...)
@Test void findsUserByUid()              // base ou=users,dc=crowd, SUB, (uid=alice): 1 entry,
                                         // mail=alice@example.com, cn=Alice Smith, uidNumber=1001
@Test void unknownUserGivesNoEntries()   // (uid=nobody): 0 entries, ResultCode.SUCCESS
@Test void wildcardListsAllUsers()       // (uid=*): alice and bob
@Test void listsGroupsWithMembers()      // base ou=groups,dc=crowd, SUB, (objectClass=*):
                                         // DN uid=dev,ou=groups,dc=crowd; member=uid=alice,ou=users,dc=crowd
@Test void writesAreRefused()            // add, modify and delete each throw LDAPException
```

UnboundID blocks empty-password binds on the client; set `LDAPConnectionOptions.setBindWithDNRequiresPassword(false)` for that test.

- [ ] **Step 2: Run to verify failure**

Run: `mvn -B -ntp test -Dtest=BindAndSearchTest`
Expected: compile failure, `LdapTestServer` and the new constructor do not exist

- [ ] **Step 3: Implement the constructor, `start`, `stop` and `LdapTestServer`**

The old constructor's Crowd client creation moves into `main`. Fix any behaviour the tests expose.

- [ ] **Step 4: Run to verify success**

Run: `mvn -B -ntp test -Dtest=BindAndSearchTest`
Expected: 9 tests pass

- [ ] **Step 5: Commit**

```bash
git add src
git commit -m "test: cover LDAP binds and searches end to end"
```

---

### Task 3: Replace string parsing of filters and group names

**Files:**
- Create: `CrowdNames.java`
- Modify: `CrowdPartition.java`
- Test: `src/test/java/net/wimpi/crowd/ldap/GroupSearchTest.java`

**Interfaces:**
- Consumes: `LdapTestServer` from Task 2.
- Produces, in `CrowdNames`:
  - `CrowdNames(SchemaManager schemaManager)`
  - `Dn user(String name)`: `uid=<name>,ou=users,dc=crowd`
  - `Dn group(String name)`: `uid=<name>,ou=groups,dc=crowd`
  - `Dn memberOf(String groupName)`: `cn=<name>,ou=groups,dc=crowd`
  - `static String nameOf(Dn dn)`: normalised value of the first RDN
  - The three builders throw `LdapInvalidDnException` and escape names with `Rdn.escapeValue`.

- [ ] **Step 1: Write the failing tests**

Set `emulate.ad.memberof=true` unless stated.

```java
@Test void memberOfListsDirectGroups()       // alice: memberOf=cn=dev,ou=groups,dc=crowd
@Test void memberOfIncludesNestedGroups()    // emulate.ad.include.nested=true: dev and all-staff, no duplicates
@Test void memberOfFilterMatches()           // base uid=alice,ou=users,dc=crowd, scope BASE,
                                             // (memberOf=cn=dev,ou=groups,dc=crowd): 1 entry
@Test void memberOfFilterRejectsOtherGroup() // same with cn=ops: 0 entries
@Test void memberFilterFindsUsersGroups()    // base ou=groups,dc=crowd, (member=uid=alice,ou=users,dc=crowd):
                                             // only dev; ops exists and is not returned
@Test void mappedGroupSetsGid()              // map.member.cn=dev, ou=groups, dc=crowd, gid=27, user without gidNumber:
                                             // gidNumber=27
@Test void userWithoutUnixAttributes()       // emulation off, no uidNumber or gidNumber: 1 entry,
                                             // mail present, uidNumber and gidNumber absent
@Test void groupNameWithCommaIsEscaped()     // group "Dev, Ops": memberOf parses as a DN whose
                                             // first RDN value is "Dev, Ops"
@Test void gidNumberFilterGivesNoEntries()   // (gidNumber=27) on ou=users: 0 entries, ResultCode.SUCCESS
```

- [ ] **Step 2: Run to verify failure**

Run: `mvn -B -ntp test -Dtest=GroupSearchTest`
Expected: FAIL, including `memberOfFilterMatches` and `memberFilterFindsUsersGroups`

- [ ] **Step 3: Implement**

- Add `CrowdNames` and use it wherever `CrowdPartition` builds a DN or reads a name from one.
- Replace the regular expressions, `readValueFromFilter` and `StringTokenizer` code with one helper that walks the filter tree: `Optional<String> equalityValue(ExprNode filter, String attributeOid)`. Compare the node's attribute type by OID, search inside `BranchNode` children, and treat `PresenceNode` on `uid` as `*`. Skip `NotNode`.
- Compare group DNs as `Dn` objects, not strings.
- Leave out attributes whose Crowd value is null, and drop null entries from result lists.
- A `gidNumber` filter returns an empty cursor. Today it returns null.

- [ ] **Step 4: Run to verify success**

Run: `mvn -B -ntp test`
Expected: all tests pass

- [ ] **Step 5: Commit**

```bash
git add src
git commit -m "fix: match memberOf and member filters by DN, not by string"
```

---

### Task 4: Expiring, thread-safe cache

**Files:**
- Modify: `CrowdPartition.java`, `CrowdLDAPServer.java`, `pom.xml` (declare `com.google.guava:guava` 33.2.1-jre directly)
- Delete: `util/LRUCacheMap.java`, `util/CacheMapExpelHandler.java`
- Test: `src/test/java/net/wimpi/crowd/ldap/CacheTest.java`

**Interfaces:**
- Consumes: `CrowdNames`, `LdapTestServer`.
- Produces: config key `cache.ttl.seconds` (default `60`; `0` turns caching off).

- [ ] **Step 1: Write the failing tests**

```java
@Test void repeatedSearchUsesCache()       // ttl 60, two searches: verify(crowd, times(1)).getUserWithAttributes("alice")
@Test void groupRemovalAppearsAfterExpiry()// ttl 1, remove alice from dev, wait up to 5 s: memberOf no longer has dev
@Test void zeroTtlDisablesCache()          // ttl 0, change mail between searches: the second returns the new mail
@Test void baseEntriesSurviveExpiry()      // ttl 1, wait 2 s: BASE search on ou=users,dc=crowd returns 1 entry
@Test void concurrentSearchesSucceed()     // 16 threads x 50 searches over 400 users, ttl 1: every search returns its own user
```

- [ ] **Step 2: Run to verify failure**

Run: `mvn -B -ntp test -Dtest=CacheTest`
Expected: `groupRemovalAppearsAfterExpiry` and `zeroTtlDisablesCache` FAIL

- [ ] **Step 3: Implement**

- Use a Guava `Cache<String, Entry>` with `maximumSize(300)` and `expireAfterWrite`, keyed by normalised DN.
- Keep the three fixed entries (`dc=crowd` and the two `ou`s) in fields, never in the cache.
- Add `@Nullable Entry resolve(Dn dn)`, which returns a fixed entry, a cached entry, or loads from Crowd. `lookup`, `hasEntry` and `findObject` all use it, so an entry expiring between two calls cannot produce an empty result.
- Do not cache failed or incomplete loads.

- [ ] **Step 4: Run to verify success**

Run: `mvn -B -ntp test`
Expected: all tests pass

- [ ] **Step 5: Commit**

```bash
git add -A src pom.xml
git commit -m "fix: expire cached users and groups"
```

---

### Task 5: Configuration and startup failures

**Files:**
- Create: `ServerConfig.java`
- Modify: `CrowdLDAPServer.java`
- Test: `src/test/java/net/wimpi/crowd/ldap/ServerConfigTest.java`, `src/test/java/net/wimpi/crowd/ldap/CrowdConnectionTest.java`

**Interfaces:**
- Produces:
  - `static Properties ServerConfig.load(File file, Map<String,String> env, Properties systemProperties) throws IOException`. Priority: system properties, then environment, then file.
  - `static CrowdClient CrowdLDAPServer.connectToCrowd(Properties crowdConfig) throws Exception`

Environment mapping: `CROWD_APP_NAME` → `application.name`, `CROWD_APP_PW` → `application.password`, `CROWD_APP_URL` → `application.login.url`, `CROWD_URL` → `crowd.server.url`.

- [ ] **Step 1: Write the failing tests**

```java
// ServerConfigTest
@Test void environmentOverridesFile()
@Test void systemPropertyOverridesEnvironment()
@Test void missingFileNamesThePath()       // IOException message contains the absolute path

// CrowdConnectionTest, with WireMock as Crowd
@Test void connectsAndAuthenticates()      // POST /rest/usermanagement/1/authentication returns user XML;
                                           // authenticateUser("alice","secret").getName() is "alice"
@Test void rejectedApplicationFails()      // Crowd answers 401: connectToCrowd throws
@Test void unreachableCrowdFails()         // closed port: connectToCrowd throws
@Test void bindsRecoverAfterCrowdOutage()  // server started; Crowd returns 503: INVALID_CREDENTIALS;
                                           // Crowd healthy again: the same bind succeeds
```

For the connection check in `connectsAndAuthenticates`, stub any other request with status 200 and body `<users expand="user"/>`.

- [ ] **Step 2: Run to verify failure**

Run: `mvn -B -ntp test -Dtest='ServerConfigTest,CrowdConnectionTest'`
Expected: compile failure, `ServerConfig` does not exist

- [ ] **Step 3: Implement**

`main` loads both property files through `ServerConfig`, calls `connectToCrowd`, then starts the server and registers a shutdown hook that calls `stop()`. Any startup exception is logged and exits with status 1; today it is logged and startup carries on. `CrowdAuthenticator` logs a Crowd outage at WARN and a wrong password at DEBUG.

- [ ] **Step 4: Run to verify success**

Run: `mvn -B -ntp test`
Expected: all tests pass

- [ ] **Step 5: Commit**

```bash
git add src
git commit -m "feat: read Crowd settings from the environment and fail fast"
```

---

### Task 6: Logback

**Files:**
- Create: `src/main/resources/logback.xml`
- Delete: `etc/log4j.properties`

- [ ] **Step 1: Add `logback.xml`**

Console output only, pattern `[%d{HH:mm:ss}] %p [%c] - %m%n`. Root level `${LOG_LEVEL:-INFO}`; `org.apache.directory` and `org.apache.mina` at `WARN`. The rolling file goes away; `-Dlogback.configurationFile=` lets an operator supply their own. The old configuration silenced this project's own logger (`FATAL`); it now follows the root level.

- [ ] **Step 2: Verify in the packaged jar, where the bundled SLF4J could interfere**

Run: `mvn -B -ntp clean package && CROWD_URL=http://127.0.0.1:1/ java -jar target/crowd-ldap-server.jar; echo "exit $?"`
Expected: log lines in the pattern above, no `StaticLoggerBinder` or `No SLF4J providers` warning, `exit 1`

- [ ] **Step 3: Commit**

```bash
git add -A src etc
git commit -m "build: replace log4j 1.x with Logback"
```

---

### Task 7: Container image

**Files:**
- Create: `Dockerfile`, `.dockerignore`
- Modify: `etc/crowd.properties`, `etc/crowd-ldap-server.properties`, `CrowdLDAPServer.java`
- Delete: `docker/`

**Interfaces:**
- Consumes: `target/crowd-ldap-server.jar`, and the environment variables from Task 5.
- Produces: an image listening on 10389, with configuration in `/app/etc`.

- [ ] **Step 1: Clean the default configuration**

`etc/crowd.properties`: name and password empty, URLs `http://localhost:8095/crowd/`. In `etc/crowd-ldap-server.properties`, comment out the `map.member.*` lines, which map group `x-dev` to the sudo gid, and add `cache.ttl.seconds=60`.

- [ ] **Step 2: Write the `Dockerfile`**

- Build stage: `FROM --platform=$BUILDPLATFORM maven:3-eclipse-temurin-21`; copy `pom.xml`, `src`, `LICENSE.txt`, `NOTICE.txt`; run `mvn -B -ntp package -DskipTests` (CI runs the tests first); create empty `/out/work`.
- Runtime stage: `FROM eclipse-temurin:21-jre`, `WORKDIR /app`, `COPY --chown=10001:10001` for the jar, `etc` and `work`. No `RUN` in this stage, so arm64 needs no emulation.
- `USER 10001`, `EXPOSE 10389`, `ENTRYPOINT ["java","-Duser.language=en","-Duser.country=US","-jar","/app/crowd-ldap-server.jar"]`.
- No `ENV` credentials.
- In `CrowdLDAPServer.main`, empty an existing `work` directory with `FileUtils.cleanDirectory` instead of deleting and recreating it, because user 10001 owns `/app/work` but not `/app`.

`.dockerignore`: `.git`, `target`, `work`, `log`, `doc`, `docs`, `*.keystore`.

- [ ] **Step 3: Verify**

Run: `docker build -t crowd-ldap-server:dev . && docker run --rm -e CROWD_URL=http://127.0.0.1:1/ crowd-ldap-server:dev; echo "exit $?"`
Expected: a Crowd connection error, no permission error, `exit 1`

Run: `docker inspect -f '{{.Config.User}} {{.Config.Env}}' crowd-ldap-server:dev`
Expected: user `10001`, and no `CROWD_` variables

- [ ] **Step 4: Commit**

```bash
git add -A Dockerfile .dockerignore docker etc src
git commit -m "build: replace the Docker setup with a non-root Java 21 image"
```

---

### Task 8: GitHub Actions and GHCR

**Files:**
- Create: `.github/workflows/ci.yml`, `.github/dependabot.yml`

- [ ] **Step 1: Write `ci.yml`**

Triggers: `pull_request`, and `push` to `master` and tags `v*`. Top-level `permissions: contents: read`. Pin each action to the commit SHA of the release below, with the version in a comment.

| Job | Runs | Steps |
|---|---|---|
| `test` | always | checkout v7.0.1; setup-java v6.3.0 (temurin 21, `cache: maven`); `mvn -B -ntp verify`, as a matrix of two: default, and with `-Pcrowd-next` |
| `image` | needs `test` | setup-buildx v4.4.1; login v4.8.0 to `ghcr.io` with `GITHUB_TOKEN`, not on PRs; metadata v6.2.0; build-push v7.4.0 for `linux/amd64,linux/arm64`, `push` only when not a PR, GitHub Actions cache |

The `image` job also checks out the code and has `permissions: contents: read, packages: write`.

Tags: `master` → `edge` and `sha-<short>`; `v3.0.0` → `3.0.0`, `3.0` and `latest`.

- [ ] **Step 2: Write `dependabot.yml`**

Weekly for `maven`, `docker` and `github-actions`. Ignore major versions of `com.atlassian.crowd:*` and `org.glassfish.jaxb:*`: the client follows the deployed Crowd server, and the two must change together.

- [ ] **Step 3: Commit, then verify on a pull request**

```bash
git add .github
git commit -m "ci: test every change and publish images to GHCR"
```

Pushing and opening the PR need the owner's go-ahead. Expected on the PR: `test` and `image` pass, and nothing is published.

- [ ] **Step 4: Verify publishing after the merge**

Run: `docker pull ghcr.io/akurdyukov/crowd-ldap-server:edge`
Expected: the pull succeeds. If access is denied, the owner sets the package to public in its GitHub settings.

---

### Task 9: README and scripts

**Files:**
- Modify: `README.md`, `run.bat`, `testAuth.sh`
- Create: `run.sh` (the README mentions one that does not exist)
- Delete: `clean.sh` (unpacks a path the server now creates itself)

- [ ] **Step 1: Update the README**

Correct the ApacheDS version (it says 1.5.7). Document Java 21, `docker run` with the four `CROWD_*` variables, mounting `/app/etc`, enabling LDAPS, `cache.ttl.seconds`, `LOG_LEVEL`, image tags, and how to release (push a `v*` tag). Fill in the blank `map.member.*` descriptions.

Add an "Upgrading from 2.x" section:
- The container listens on 10389, not 389.
- Configuration moved from `/etc` to `/app/etc`.
- The image has no default Crowd URL or credentials.
- The server exits if Crowd is unreachable at startup.
- Logs go to the console, and `log4j.properties` is ignored.

- [ ] **Step 2: Fix the scripts**

`run.sh` and `run.bat` start `target/crowd-ldap-server.jar`. In `testAuth.sh`, the group search base becomes `uid=${GROUP_ID},ou=groups,dc=crowd`.

- [ ] **Step 3: Final check**

Run: `mvn -B -ntp clean verify && git grep -nE 'log4j|simpleway|2\.0\.1-SNAPSHOT|java:8' -- ':!docs'`
Expected: `BUILD SUCCESS`, and the only `log4j` match is the README upgrade note

- [ ] **Step 4: Commit**

```bash
git add -A README.md run.sh run.bat testAuth.sh clean.sh
git commit -m "docs: describe the Java 21 release and container image"
```

## Before the first release

- Run `testAuth.sh` and at least one real LDAP client against the real Crowd 5.2.4 server. The automated tests use a fake one.
- If the `ldap@password` value committed in `docker/` was ever a real password, change it in Crowd. Deleting the file leaves it in git history.

## When Crowd is upgraded

1. Run a staging copy of the bridge, built with `-Pcrowd-next`, against the upgraded Crowd, and repeat the checks above.
2. Set `crowd.version` to the release matching the server and `jaxb.version` to the matching 4.0 release. For client 8.x also set `java.minimum` to 25 and move the `Dockerfile` images and CI to Java 25. Remove the `crowd-next` profile and its CI matrix entry.
3. Release a new version.
