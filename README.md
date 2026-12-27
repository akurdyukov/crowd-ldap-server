# Crowd LDAP Server

An LDAP server that checks passwords and looks up users and groups in Atlassian Crowd, through the Crowd REST API.
It lets devices and applications that only speak LDAP use Crowd accounts. It is read-only and built on
[Apache Directory Server](https://directory.apache.org/apacheds/) 2.0.

## Run with Docker

```sh
docker run -p 389:10389 \
  -e CROWD_URL=https://crowd.example.com/crowd/ \
  -e CROWD_APP_URL=https://crowd.example.com/crowd/console/ \
  -e CROWD_APP_NAME=ldap \
  -e CROWD_APP_PW=<application password> \
  ghcr.io/akurdyukov/crowd-ldap-server:latest
```

| Tag | Content |
|---|---|
| `latest`, `3.0`, `3.0.0` | Releases |
| `edge`, `sha-<commit>` | The current `master` branch |

To change other settings, mount your own copy of [`etc`](etc) at `/app/etc`. The container runs as user 10001, which
must be able to read those files.

## Run from source

You need Java 21 and Maven 3.9 or newer.

```sh
mvn package
./run.sh
```

## Set up Crowd

Add a generic application in Crowd, give it a password, and allow the address the LDAP server connects from.

![Password](doc/Password.png)

![Addresses](doc/Remote_Addresses.png)

## Configuration

The server reads two files from `etc` in its working directory. A Java system property with the same name
(`-Dlistener.port=1389`) overrides either file.

`crowd.properties` is the connection to Crowd. These environment variables override it:

| Variable | Property |
|---|---|
| `CROWD_URL` | `crowd.server.url` |
| `CROWD_APP_URL` | `application.login.url` |
| `CROWD_APP_NAME` | `application.name` |
| `CROWD_APP_PW` | `application.password` |

`crowd.properties` can also set `http.timeout` (connecting, default 5000 ms) and `socket.timeout` (waiting for an
answer, default 10000 ms).

`crowd-ldap-server.properties` is the LDAP side:

| Property | Description | Default |
|---|---|---|
| `listener.port` | Port to listen on | `10389` |
| `ssl.enabled` | Serve LDAPS on that port instead of LDAP | `false` |
| `ssl.keystore` | Keystore file | `etc/crowd-ldap-server.keystore` |
| `ssl.certificate.password` | Keystore password | `changeit` |
| `cache.ttl.seconds` | How long users and groups are remembered; `0` turns this off | `60` |
| `emulate.ad.memberof` | Give users a `memberOf` attribute, as Active Directory does | `false` |
| `emulate.ad.include.nested` | Include nested groups in `memberOf` | `false` |
| `map.member.cn`, `map.member.ou`, `map.member.dc` | The group, as in `cn=<cn>,ou=<ou>,dc=<dc>`, whose members get the gid below. Needs `emulate.ad.memberof` | |
| `map.member.gid` | `gidNumber` for members of that group who have none in Crowd | |

The `etc` files in this repository and in the image turn both `emulate` settings on.

`makeKeyStore.sh` creates a keystore for LDAPS.

Logs go to the console. Set `LOG_LEVEL=DEBUG` for more detail, or use your own Logback file with
`-Dlogback.configurationFile=`. In Docker, pass Java options through `JAVA_TOOL_OPTIONS`.

## Use it from a client

| Setting | Value |
|---|---|
| Bind DN | `uid=<user>,ou=users,dc=crowd` (`cn=<user>,...` works, too) |
| User base | `ou=users,dc=crowd`, filter `(uid=<user>)` |
| Group base | `ou=groups,dc=crowd`, filter `(member=uid=<user>,ou=users,dc=crowd)` |
| Only members of a group | `(&(uid=<user>)(memberOf=cn=<group>,ou=groups,dc=crowd))` |

Only DNs of exactly these two forms can bind; `<user>` is the Crowd user name in both. Start searches at the user or
group base; searches from `dc=crowd` find nothing.

- **Users** are found by `uid`. Conditions on other attributes are ignored, unless the filter mentions `memberOf`:
  then the whole filter has to match. A search by `gidNumber` finds no users.
- **Groups** have to match the whole filter.
- An `objectClass` the entry lacks, such as `posixAccount`, is ignored.
- `memberOf` works with a complete group DN or `*`. Other forms, such as `(memberOf=cn=dev*)`, find nobody. So does
  any `memberOf` condition while `emulate.ad.memberof` is off.

If Crowd cannot be reached, searches fail with `unavailable` (52), and logins with `invalidCredentials` (49).

```sh
ldapsearch -x -W -H ldap://localhost:10389 -D 'uid=jira,ou=users,dc=crowd' -b ou=users,dc=crowd uid=jira
```

`testAuth.sh <user> <group>` does this for a user and a group.

## Crowd versions

The default build uses the Crowd 5.2 client. The `crowd-next` profile uses the Crowd 8 client, which needs Java 25:

```sh
mvn package -Pcrowd-next
```

## Upgrading from 2.x

- Java 21 is required.
- The container listens on 10389, not 389, and does not run as root.
- Its configuration moved from `/etc` to `/app/etc`.
- The image has no default Crowd address or password.
- The server exits if it cannot reach Crowd at startup.
- Logs go only to the console, and `log4j.properties` is ignored.
- Changes in Crowd appear after `cache.ttl.seconds`, without a restart.
- `memberOf` conditions now also apply to searches below `ou=users,dc=crowd`. They used to be ignored there.
- Bind DNs have to be `uid=<user>,ou=users,dc=crowd` or `cn=<user>,ou=users,dc=crowd`. Any DN that began with the user
  name used to work.
- Group searches apply the whole filter. They used to look only at `member`.
- Searches fail while Crowd is unavailable. They used to find nothing.
- Results are no longer cut off at 100 entries.
- Nobody can change the server's own `ou=system` and `ou=schema` entries over LDAP.
- The example that gave the group `x-dev` gid 27 is now commented out.

## Release

Set the version in `pom.xml`, then push a tag such as `v3.0.0`. GitHub Actions tests it and publishes the image.

## Origin

A fork of [dwimberger/crowd-ldap-server](https://github.com/dwimberger/crowd-ldap-server).
