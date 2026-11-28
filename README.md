# JServ

JServ is a Java 17 service framework for connecting to an IRC network over the
P10 server protocol. It registers each configured service as a separate IRC
nick and routes private messages to that service.

JServ is inspired by and derived from [Newserv](https://codeberg.org/quakenet/newserv).

## Contents

- [Project status](#project-status)
- [Requirements and quick start](#requirements-and-quick-start)
- [Configuration](#configuration)
- [Management API](#management-api)
- [Included services](#included-services)
- [ChanServ details](#chanserv-details)
- [Data storage and mail delivery](#data-storage-and-mail-delivery)
- [Adding a service](#adding-a-service)
- [Build](#build)
- [License](#license)

## Project status

The project currently includes:

- A P10 link client that registers the local server and configured service
  users, tracks network state, dispatches events, and reconnects after a
  disconnection.
- A service API for private messages, network events, current network state,
  channel operations, and periodic timer callbacks.
- Per-server P10 route-latency probes, displayed alongside user counts in
  InfoServ's server list.
- An optional secure WebSocket API (token + password) for real-time network
  events, read-only queries, configured server commands and service
  functions, bound to loopback and disabled by default.
- Fourteen built-in service types, including help, channel recovery, nickname
  history, search, and Newserv-compatible IP/CIDR trust policy.
- Shared JDBC access for SQLite and PostgreSQL. Persistent services manage
  their own tables in the configured database.

JServ includes substantial ports of services from Newserv and related
standalone projects, but is not a complete replacement for every original
module. Known gaps and service-specific constraints are noted below.

## Requirements and quick start

- Java 17 or newer
- Maven
- A P10 uplink configured to accept this server's name, numeric, and password

Build and run from the project directory:

```shell
mvn clean package
java -jar target/jserv-1.0-SNAPSHOT-jar-with-dependencies.jar config.json
```

Update the connection settings in `config.json` before connecting. Keep real
passwords, database credentials, and API bearer tokens out of version control.
The optional `--debug` argument logs incoming and outgoing P10 traffic, which
can include user messages and host information:

```shell
java -jar target/jserv-1.0-SNAPSHOT-jar-with-dependencies.jar config.json --debug
```

When the uplink disconnects, JServ logs the failure and attempts to reconnect.

## Configuration

The configuration is JSON. The following is a minimal example with InfoServ
and ChanServ enabled:

```json
{
  "connection": {
    "host": "127.0.0.1",
    "port": 4400,
    "password": "replace-with-link-password",
    "serverName": "jserv.example.net",
    "description": "JServ services",
    "numeric": "JS",
    "ident": "jserv",
    "account": "JServ"
  },
  "serviceChannel": "#services",
  "database": {
    "type": "sqlite",
    "path": "data/jserv.db"
  },
  "services": [
    {
      "type": "info",
      "nick": "InfoServ",
      "ident": "infoserv",
      "account": "InfoServ",
      "description": "Network information",
      "enabled": true
    },
    {
      "type": "chanserv",
      "nick": "ChanServ",
      "ident": "chanserv",
      "account": "ChanServ",
      "description": "Channel registration and access",
      "enabled": true
    },
    {
      "type": "a4stats",
      "nick": "StatsServ",
      "ident": "a4stats",
      "account": "StatsServ",
      "description": "Optional channel activity statistics",
      "channelServiceNick": "ChanServ",
      "enabled": false
    }
  ]
}
```

### Connection and service settings

| Setting | Meaning |
| --- | --- |
| `connection.host`, `connection.port` | P10 uplink address and port |
| `connection.password` | P10 link password |
| `connection.serverName`, `connection.description` | Local server identity |
| `connection.numeric` | Two-character P10 server numeric (`A-Z` or `0-9`) |
| `connection.ident`, `connection.account` | Identity fields for the local server user |
| `serviceChannel` | Channel eligible service users join together in the local P10 burst; defaults to `#twilightzone` when omitted or empty |
| `services` | Service users to register; at least one must be enabled |
| `services[].type` | Service factory type, such as `chanserv` |
| `services[].nick`, `ident`, `account`, `description` | Identity and description of that service user |
| `services[].enabled` | Whether to register this service; defaults to `true` |
| `services[].joinServiceChannel` | Override the service's default service-channel join behavior |
| Other service properties | Passed as string options; JSON strings, numbers, and booleans are accepted |

### Management API

The optional API (secure WebSocket only) lets external tools run **configured IRC/P10 server commands** and **service functions**. It is disabled by default and only listens on loopback (`127.0.0.1`/`::1`); expose it through a reverse proxy if needed.

#### Security model

* TLS is mandatory (PKCS12 keystore, TLS 1.3/1.2). Create one with `keytool -genkeypair -alias api -keyalg RSA -keysize 2048 -storetype PKCS12 -keystore api.p12 -validity 365 -ext san=ip:127.0.0.1`. Export the certificate for clients with `keytool -exportcert -rfc -alias api -keystore api.p12 -file api.pem` (clients use it as trusted certificate).
* The connection needs **both** `Authorization: Bearer <token>` (>= 32 chars) and `X-API-Password: <password>` (>= 16 printable ASCII chars, different from the token) in the WebSocket handshake. Otherwise the handshake is rejected.
* Global rate limit (`rateLimitPerMinute`, default 30) for commands and function calls: `rate_limited`.
* Only commands and functions defined in `config.json` are reachable. Values are validated (no control characters, patterns are full-matched), so no extra protocol lines can be injected. Log entries contain names, never values.
* Granted functions are trusted: the service allowlist is per service/function, not per target. `"*"` and `kill` are powerful; grant sparingly.

#### Configuration

```json
"api": {
  "enabled": true,
  "port": 8088,
  "token": "<32+ random characters>",
  "password": "<16+ characters, different from the token>",
  "tls": {"keystore": "api.p12", "keystorePassword": "...", "keystoreType": "PKCS12"},
  "rateLimitPerMinute": 30,
  "commands": {
    "wallops": {
      "description": "Send a wallops message",
      "source": "server",
      "template": "WA :{message}",
      "params": {"message": {"description": "Text", "multiword": true, "pattern": ".{1,400}"}}
    }
  },
  "services": {"InfoServ": ["info", "message", "notice"]}
}
```

* `commands.<name>`: `source` is `server` or the nick of an enabled service; JServ prefixes the line with that numeric. `template` is a P10 command (`[A-Z]{1,12}`) followed by arguments. Placeholders: `{server}`, `{source}`, `{now}` and declared params. Every param must be used and is required. A `multiword` param is only allowed as the final `:{name}`. Default patterns: `\S{1,255}` (single token) or `.{1,400}` (multiword); custom patterns use RE2 syntax.
* `services.<Nick>`: allowed function names, or `"*"` for all. The nick must match an enabled service's `nick`, even when the API is disabled.
* Raw lines do not update JServ's local network state; prefer service functions such as `kill` or `kick` where state tracking matters.

#### Connection (WebSocket only)

The API is served **exclusively over a secure WebSocket** (`wss://127.0.0.1:<api.port>/`, default port `8088`). There are no HTTP endpoints; plain HTTP requests are not answered. Authentication happens during the upgrade handshake with the headers `Authorization: Bearer <token>` and `X-API-Password: <password>`; if either is missing or wrong, the handshake is rejected. The WebSocket library reports every rejected handshake to the client as `404 Not Found`; the JServ log then shows `API WebSocket handshake rejected`. At most 8 clients are served, frames are limited to 64 KiB, and idle connections are pinged every 30 seconds. Browsers cannot set custom handshake headers, so use a non-browser client or a reverse proxy that adds them.

```sh
websocat -k -H "Authorization: Bearer $TOKEN" -H "X-API-Password: $PASS" wss://127.0.0.1:8088/
```

The example uses `-k` (no certificate verification) for the self-signed certificate; prefer trusting `api.pem` in your client.

#### Messages

Everything is JSON text frames, one object per frame.

**Server to client**

* `{"type":"hello"}` right after connecting.
* Every network event as `{"type":"UserJoined","time":"...","nick":"Alice","channel":"#chan"}`. Types: ServerIntroduced, ServerLinked, ServerRemoved, UserIntroduced, NickChanged, UserRemoved, ChannelCreated, ChannelBurst, ChannelTopicChanged, ChannelModesChanged, MessageReceived, UserJoined, UserParted, UserKicked, UserModesChanged, UserAccountChanged, UserAwayChanged, UserHostChanged, UserCloaksChanged. Hosts and IP addresses are never included, and only messages to channels (`#...`) are sent; private messages to services are not.
* Responses to your instructions: `{"id":"1","ok":true,"result":...}` or `{"id":"1","ok":false,"error":"<code>","detail":"..."}`.

**Client to server** (`id` is optional, max. 64 characters, and is echoed in the response)

| `type` | Fields | Purpose |
|---|---|---|
| `capabilities` | - | Lists read-only queries, configured commands and allowed service functions with their parameters |
| `query` | `command`, `arguments` | Read-only network queries: ISON, ISACCOUNTON, WHOIS, ONCHAN, STATUS, SERVICESONCHAN, COUNTHOST |
| `command` | `name`, `params` | Runs a configured server command |
| `function` | `service`, `function`, `params` | Calls an allowed service function; list parameters are JSON arrays |

```json
{"id":"0","type":"capabilities"}
{"id":"1","type":"query","command":"ISON","arguments":["Alice"]}
{"id":"2","type":"command","name":"wallops","params":{"message":"Hello"}}
{"id":"3","type":"function","service":"InfoServ","function":"message","params":{"target":"#chan","message":"Hi"}}
```

Allowlists, parameter validation and the rate limit apply to every instruction.

| Error code | Meaning |
|---|---|
| `invalid_request` | Not valid JSON, unknown `type`, or a missing/mistyped field |
| `unknown_command`, `unknown_service`, `unknown_function` | Name not configured |
| `function_not_allowed` | The function is not in the service allowlist |
| `unknown_parameter`, `missing_parameter`, `invalid_parameter` | Parameter problems (`detail` names the parameter) |
| `rejected` | The service refused the input |
| `not_supported`, `unavailable` | Function not supported / link to the IRC network not ready |
| `user_not_found`, `channel_not_found` | Query target does not exist |
| `invalid_arguments`, `invalid_argument_count`, `too_many_arguments` | Invalid `arguments` of a `query` |
| `rate_limited` | `rateLimitPerMinute` exceeded |
| `unsupported_command` | Unknown read-only query |

#### Built-in service functions

Available on every service when allowed: `info`, `message` (target, message), `notice`, `join`, `part`, `kick`, `invite`, `topic`, `modes`, `kill` and `relay` (sends a command as a temporary client and returns the replies, max 100 lines / 10 s). Service-specific: NickHistory `history` (nick, optional limit 1-50). Send a `capabilities` instruction for exact parameters.

#### Adding functions to a service

Override `apiFunctions()` in your `P10Service` and return `ApiFunction` entries (name `[a-z][a-z0-9_]{0,31}`, description, `Param.required/optional/requiredList`, and an invoker returning a `JsonObject`). Throw `IllegalArgumentException` for bad input (400). See `NickHistoryService`.

### Database settings

All services receive the same `database` configuration:

| Setting | Meaning |
| --- | --- |
| `database.type` | `sqlite` (default) or `postgresql` |
| `database.path` | SQLite file path; defaults to `data/jserv.db` |
| `database.url` | PostgreSQL JDBC URL, beginning with `jdbc:postgresql:` |
| `database.username`, `database.password` | Optional PostgreSQL credentials |

The database implementation is in
[Database.java](src/main/java/net/midiandmore/jserv/Database.java). A legacy
per-service `storage` block is still accepted if the top-level `database`
block is absent. PostgreSQL connections used by the services and channel
timestamp store are pooled; SQLite connections are not.

## Included services

All services are registered through Java's `ServiceLoader`. Use
`/msg <service-nick> HELP` or `SHOWCOMMANDS` for the live command list; use
`HELP <command>` for command-specific syntax.

| Type | Purpose and current functionality |
| --- | --- |
| `info` | `NETWORK`, `SERVER`, filtered `SERVERLIST` with per-server user counts and latency, `USERSTATS`, `CHANNEL`, and visibility-aware `WHOIS` with sign-on age; also `VERSION` and help. |
| `echo` | `ECHO <text>` for basic service/API testing. |
| `chanserv` | Account registration and authentication, channel registration/access, channel policy enforcement, moderation, bans, and channel suspensions. See [ChanServ details](#chanserv-details). |
| `hostserv` | `VHOST`, `UHOST`, and `WHOAMI`; registered hosts are available to users with the applicable account privilege. |
| `sasl` | SASL `PLAIN` and `SCRAM-SHA-1`, `SCRAM-SHA-256`, and `SCRAM-SHA-512` authentication against ChanServ accounts. |
| `request` | `REQUESTBOT`, `REQUESTOP`, and `REQUESTSPAMSCAN`, plus operator request-block and statistics commands. |
| `spamscan` | Channel spam and bad-word scanning, optional DNSBL checks, and G-line actions. |
| `operserv` | Newserv `control`-style account, operator, channel, and G-line administration. Some original commands are not ported. |
| `helpserv` | Interactive Newserv-style help menus, configurable support queues, and staff commands. |
| `chanfix` | Tracks channel operator time and can restore op to a qualified member of an opless channel. |
| `nickhistory` | `WHOWAS` and `HISTORY` for nickname changes and departures observed while JServ is running. |
| `search` | Searches online nicknames and visible channel names. |
| `trusts` | Newserv-style trust groups, IP/CIDR matching, IAuth policy socket, and optional XSB master/slave replication. |
| `a4stats` | Native Java port of Newserv A4Stats: channel activity totals, top users, recent topics, and kick history with per-channel privacy. |

### A4Stats

Configure a service with `"type": "a4stats"` and a unique nick (for example
`StatsServ`). IRC operators can enable collection with
`ADDCHAN <#channel> [privacy]`; privacy defaults to `1`. A4Stats only joins a
monitored channel while it is non-empty and its configured channel service
(by default `ChanServ`) is present. Override that nick with the service option
`"channelServiceNick": "OtherChanServ"`.

The service provides `STATS`, `TOP`, `HOURS`, `FINDUSER`, `RELATIONS`,
`TOPICS`, and `KICKS` for enabled channels. `STATS` includes line, word,
character, action, mood, question/exclamation, capitalization, highlight,
slap, operator, configured-term, activity-rating, and consecutive-message
streak counts. `FINDUSER` accepts `*` and `?` wildcards. `HOURS` shows channel
or per-user message counts by UTC hour;
`RELATIONS` summarizes users who have spoken within the same two-minute
window. Channel operator and deoperator actions are included in user stats.
Use
`PRIVACY <#channel> <0|1|2>` to change who may read their stored statistics:
`0` is public, `1` requires current channel membership, and `2`
requires an authenticated network account. `DELCHAN` disables collection but
retains existing history. User identity uses account IDs/accounts when
available and otherwise a session-only numeric/sign-on key; nicknames are
retained for display and IP addresses are not stored.
Statistics, topic history, kick history, and channel settings persist in the
shared database. Recent topic and kick histories retain the latest ten entries
per channel. No Nterfacer wire protocol is exposed; related read-only query
operations are available through JServ's independent loopback JSON API. An
optional comma-separated `foulWords` service setting enables a private
counter for configured terms; the terms themselves are not stored.

### HelpServ

The existing `topic.<name>` options remain supported. For a Newserv-style
numbered help menu, provide `helpFile` (a UTF-8 menu file) or a multiline
`menu` service option. Menu entries use indentation for nesting, `*` lines for
answers, and `$` lines for aliases. `HELP` starts at the top, numeric
selections navigate entries, `0` returns to the previous menu, and `SEARCH`
searches configured topics and menu text.

For example, the `menu` value can contain:

```text
Welcome
 *Choose a help topic.
 Accounts
  *See the account setup guide at https://example.net/accounts.
  Passwords
   *Use a unique password.
```

Set `supportChannels` to a comma-separated list of channels for HelpServ to
join. `queueChannels` selects which of those start with an active queue; it
defaults to all configured support channels. HelpServ administrators can use
`ADDCHAN <#channel>`, `DELCHAN <#channel>`, and staff can use `LISTCHAN` to
manage dynamic support channels; these changes persist in the shared database.
`#twilightzone` is reserved for HelpServ support-channel management and will not
be added as a managed support channel. Users can use `ENQUEUE`,
`DEQUEUE`, `QUEUESTATUS`, and `INVITE`. Helpers use `NEXT`, `DONE`, `QUEUEON`,
and `QUEUEOFF`; `QUEUE <#channel> [summary|list|on|off|next|done|maintain|reset]`
offers the HelpMod-style combined queue interface. `AUTOQUEUE <#channel>
[amount]` automatically advances the queue to maintain up to 25 active requests.
Staff can persist per-channel queue state with `CHANCONF`,
configure join messages with `WELCOME`, and manage channel topics, membership
modes, kicks, and messages with `TOPIC`, `OP`, `DEOP`, `VOICE`, `DEVOICE`,
`KICK`, and `MESSAGE`. `CHECKCHANNEL` provides a staff-only channel snapshot.
These channel commands are limited to channels listed in `supportChannels`.
Queue state and welcome messages are stored in the shared database.
HelpServ joins the shared `serviceChannel` unless its configuration sets
`"joinServiceChannel": false`; it also independently joins its configured or
dynamically managed support channels.
HelpMod-compatible informational commands include `WHOAMI`, staff-only
`WHOIS <nick ...>`, trial-only `CHANNEL <#channel>`, oper-only `STATUS`, and
`VERSION`. `WHOIS` reports online account and queue details; `CHANNEL` lists
members only in configured support channels. `SHOWCOMMANDS [level]` and
`COMMAND <name>` use one command catalog with required HelpServ levels;
`ALIASES` lists configured help-menu aliases.
Enable ticket-gated invitations with `CHANCONF <#channel> TICKET ON`. Helpers
can issue tickets using `TICKET <#channel> <nick> [duration] [message]`;
durations use `s`, `m`, `h`, or `d` (default `2d`, maximum `60d`). Only
authenticated `peon` or `friend` accounts can receive tickets. `INVITE` consumes
a valid ticket on ticket-gated channels, while staff bypass the ticket check.
Staff can use `TICKETS`, `SHOWTICKET`, `RESOLVE`, and `TICKETMSG` to list,
inspect, revoke, and set channel ticket information. Ticket settings and active
tickets persist in the shared database. Channel censor rules are managed with
`CENSOR <#channel> ADD [WARN|KICK|CHANBAN] <regex> [reason]`, `CENSOR
<#channel> DEL <regex|#index>`, and `CENSOR <#channel> LIST`; enable processing
with `CHANCONF <#channel> CENSOR ON`. Rules persist in the shared database.
`WARN` requires a reason; `KICK` is the default, and `CHANBAN` adds a channel
ban before kicking. Patterns use Java regular-expression syntax and match
case-insensitively. Newserv's network-wide censor ban type is intentionally not
implemented here. Activity statistics can be enabled using
`CHANCONF <#channel> STATS ON`. `CHANSTATS <#channel> [days]` reports daily
channel lines, words, joins, queue entries, and staff lines for up to 30 days.
`STATS <#channel> [#account] [days]` shows per-account activity; staff can view
their own data and HelpServ administrators can select another account. Daily
statistics persist in the shared database. `TOP10 <#channel> [days]` ranks the most active staff accounts by staff message
count. Trial helpers can use `RATING <#channel> [days]` for their own recent
activity totals. `ACTIVESTAFF <#channel>` lists helpers currently present;
operators can configure five-minute activity reports with
`REPORT <#source> [#destination|OFF]`.
HelpServ also accepts its commands in configured support channels with a
leading `?` or `??`, for example `?QUEUESTATUS #help`, `??QUEUESTATUS #help`,
or `??TOPIC #help`. Channel commands are enabled by default and can be disabled or re-enabled with
`CHANCONF <#channel> COMMANDS OFF|ON`; command responses are sent to the
channel, while direct notices to affected users remain private.
HelpMod-style response terms are managed by staff with
`TERM <#channel|GLOBAL> ADD <name> <description>`, `TERM <#channel|GLOBAL>
DEL <name ...>`, `TERM <#channel|GLOBAL> GET <name>`,
`TERM <#channel|GLOBAL> FIND <pattern>`, `TERM <#channel|GLOBAL> LIST
[pattern]`, and `TERM <#channel|GLOBAL> LISTFULL`. Channel terms take precedence
over global terms; exact names are checked before partial name or description
matches. `? <#channel> <term>` looks up a response term, while
`TERMSTATS <#channel|GLOBAL>` displays persistent usage counts. Terms and their
usage counts persist in the shared database.
In a support channel, `?? <term>` looks up a term, while
`??+ <term> <nick ...>` or `??- <term> <nick ...>` addresses it to channel
members and, when queueing is enabled, marks those users as served/removed
from the queue. `??+` also advances the queue by the number of addressed users;
`??+` without a term advances one queue position. These queue actions require
trial access.
Staff can use `CHANBAN <#channel> [LIST|ADD|DEL <mask ...>]` to manage live
channel bans, `DNMO <#channel> <nick>` to move a queued user to the back, and
`EVERYONEOUT <#channel> [ALL|UNAUTHED] [reason]` to set the channel invite-only
and remove regular users. `IDLEKICK <#channel> [duration|OFF]` configures
operator-level idle removal for regular users. `OUT <nick> [duration]` applies
a temporary HelpServ-only restriction (one hour by default, up to 30 days).
Configure staff privileges with options such as
`staffAccount.helper: "trial"`; supported levels are `trial`, `staff`, `oper`,
`admin`, `friend`, `peon`, and `improper`. Network IRC operators receive at
least `oper` privileges automatically; a higher configured HelpServ role such
as `admin` is retained.
When an account exists in ChanServ, HelpServ authorization is taken from its
ChanServ user flags instead of HelpServ's legacy role: `+h` grants trial helper,
`+q` staff, `+o` oper, and `+a` or `+d` admin. Manage these permissions through
ChanServ `USERFLAGS`; configured HelpServ roles remain a compatibility fallback
for accounts not registered with ChanServ.
Staff roles are stored in the shared database. `TRIAL`, `STAFF`, `OPER`,
`ADMIN`, `FRIEND`, `PEON`, `IMPROPER`, `DELUSER`, and `LISTUSER` provide basic
account administration; a configured `staffAccount.*` entry bootstraps a role
only when no stored role exists.

This ports the interactive menu, level-aware command catalog, response terms,
channel queue and automatic advancement, selected channel configuration,
moderation workflows, ticket-gated invitations, channel-scoped censoring,
activity reports, and daily activity summaries. Global HelpMod bans and its
Newserv-specific runtime help-file/editor commands are not available through
JServ's current service API.

### ChanFix

ChanFix records operator time in the shared database, flushing scores at least
once per minute and using a rolling 30-day score window. `SCORE <#channel>`
shows the top scores. `FIX <#channel>` is an explicit request: the requester
must be on an opless channel, the network must not be mid-split, and the
highest-scoring current member must meet
`minimumScoreSeconds` (default `300`). Scores identify authenticated users by
account and unauthenticated users by their current nick. This is a lightweight
JServ recovery service, not full Newserv ChanFix parity.

### NickHistory

`WHOWAS <nick>` shows the latest stored event and `HISTORY <nick>` shows up to
five. JServ records nick changes and removals it observes after startup; it
does not import history from another services installation. Records omit
account and host details and expire after `retentionDays` (default `90`).

### SearchServ

`NICK <text>` and `CHANNEL <text>` (or `SEARCH NICK|CHANNEL <text>`) perform
case-insensitive substring searches of current network state. Results are
capped at 20, and secret/private channels are hidden from non-members.
IRC operators can also use `TGROUP <group>` or `THASTRUST` (also available
through `SEARCH`) to find online users matched by TrustServ. `TGROUP` uses the
most-specific matching trust host, matching TrustServ policy selection.

### TrustServ

Trusts now uses Newserv's trust-group model: IP/CIDR hosts, most-specific
network matching, per-group connection and ident limits, required ident,
per-node limits, unthrottling, expiry, usage metadata, and cleanup flags.
`TRUSTGROUPADD/DEL/MODIFY`, `TRUSTADD/DEL`, `TRUSTHOSTMODIFY`, `TRUSTLIST`,
`TRUSTSPEW`, `TRUSTLOG`, `TRUSTLOGGREP`, `TRUSTCOMMENT`, and
`TRUSTGLINESUGGEST` are available to IRC operators. Developer-only actions
also require an account in `developerAccounts`. `TRUSTLIST` accepts `*` and
`?` wildcards in group-name selectors. `TRUSTGLINESUGGEST` evaluates the full
requested IP/CIDR range. SearchServ's `TGROUP` and `THASTRUST` commands find
online users by their most-specific matching trust. Use `TRUSTLIST &<qid>` to
look up a group by its `Qwhois` contact, or add `-v` to show group metadata,
including its creator, contact, comment, and usage counters.
When trust CIDRs overlap, policy limits, usage counters, and `TRUSTSPEW` assign
each user only to the group selected by the most-specific matching host.
`TRUSTLIST` also shows the containing trust-host hierarchy; hosts belonging to
other groups are labeled. Child networks are marked with `*` and displayed with
`TRUSTLIST -v`.

Newserv-compatible IAuth checks use the TRUST TCP protocol. Enable it with
`policyEnabled`, set `policyPort` (Newserv's default is `5776`), and add each
authorized client as a service option named `policyServer.<server-name>` with
its shared secret as the value. For example:

```json
{
  "type": "trusts",
  "nick": "TrustServ",
  "ident": "trustserv",
  "account": "TrustServ",
  "description": "Newserv-compatible IP/CIDR trust policy",
  "policyEnabled": true,
  "policyServer.iauth.example.net": "use-the-same-secret-as-iauth"
}
```

Set `nick`, `ident`, and `account` to the desired TrustServ identity. Keep the
IAuth shared secret private; do not commit a real value to version control.
The listener binds to `127.0.0.1` by default;
set `policyBindAddress` only when the IAuth peer is on a private, firewalled
network. The TRUST protocol uses legacy HMAC-MD5 authentication and does not
provide transport encryption, so do not expose the port to untrusted networks.
`enforcePolicyAuth` and `enforcePolicyIrc` control enforcement; both default to
disabled, matching Newserv's policy-module defaults. `TRUSTPOLICYAUTH` and
`TRUSTPOLICYIRC` can change these settings at runtime.

For Newserv trust-data replication, set `role` to `master` or `slave`. Slaves
also require `masterServer` with the master's exact server name. Replication
uses Newserv's XSB1 private-message commands over the P10 network, including
snapshot digest verification and incremental group/host updates. JServ registers
the corresponding `XSB1-<SHA1(server-name)>` service user automatically.
`xsbServiceMasks` is a comma-separated list of server-name masks; it defaults
to Newserv's `services*.*.quakenet.org`. A standalone role disables XSB.

### HostServ

HostServ provides `VHOST <ident> <host>`, `UHOST <nick> <ident> <host>`,
`WHOAMI`, `VERSION`, and help. Its default registered-host suffix is
`.users.midiandmore.net`; `reg_host` can override it. Privileges are read from
the account `flags` column.

### SASL

SASL supports `PLAIN` and the SCRAM mechanisms listed above. Authentication is
performed directly against ChanServ accounts without a remote-auth round trip.
Successful authentication links the network user to the account. SCRAM
verifiers are stored when a password is set; existing accounts get a verifier
after their next successful `AUTH` or `PLAIN` login.

### Request

`REQUESTBOT` registers the requested channel for the user's account and asks
ChanServ to join. `REQUESTSPAMSCAN` adds a channel to SpamScan and requires
ChanServ. `REQUESTOP` requests op status in a channel without an operator.
Operators can manage request blocks with `ADDBLOCK`, `DELBLOCK`, and
`LISTBLOCKS`, and inspect `STATS`.

Options:

| Option | Default | Meaning |
| --- | --- | --- |
| `chanservNick` | Local ChanServ nick | ChanServ target for requests |
| `spamscanNick` | Local SpamScan nick | SpamScan target for requests |
| `minConnectSeconds` | `300` | Minimum connection age for request checks |
| `fastTrackTargets` | `2` | Request fast-track limit per account and hour |

ChanFix is available as a separate optional service; `REQUESTOP` retains its
existing connection-age and channel-op checks and does not consult ChanFix
scores. Chanstats, Q, and L-based checks are not applicable to this port.

### SpamScan

SpamScan scans channels it has joined and can apply G-lines. Its commands
include `ADDCHAN`, `DELCHAN`, `BADWORD`, and `SCORE`. Configuration options include
`badwordsFile`, `glineBadwordsFile`, `charsFile`, `glineDuration`,
`violationUrl`, and `dnsbl`. Channel registrations and scan-related data are
stored in `jserv_spamscan_*` tables.

### OperServ

OperServ ports the Newserv `control` module. Its command set includes:

- G-lines: `GLINE`, `BLOCK`, `SMARTGLINE`, `UNGLINE`, `DESTROYGLINE`,
  `GLSTATS`, `GLIST`, `GLINELOG`, `GLINEUNDO`, `SYNCGLINES`, and
  `CLEANUPGLINES`
- Server jupes: `ADDJUPE`, `ACTIVATEJUPE`, `DEACTIVATEJUPE`, and `JUPELIST`
- User and network administration: `HELLO`, `USERFLAGS`, `NOTICEFLAGS`,
  `DELUSER`, `LISTUSERS`, `STATUS`, `WHOIS`, `CHANNEL`, `KILL`, `KICK`,
  `SPEW`, `SPEWCHAN`, and `COMPARE`
- Broadcasts: `BROADCAST`, `OBROADCAST`, `MBROADCAST`, and `SBROADCAST`
- Help: `SHOWCOMMANDS` and `HELP`

The first OperServ `HELLO` creates a developer account (`+dos`). OperServ
stores its users, G-Lines, and server jupes in `jserv_operserv_users`,
`jserv_operserv_glines`, and `jserv_jupes`. Server jupes are replicated over
the P10 link, expire automatically, and are limited to seven days. The JUPE
commands currently support server jupes only; Newserv's JUPE module does not
provide nickname or channel jupes. SpamScan G-Lines use the same G-Line store
and can be managed through OperServ. G-Lines created by other servers or
services are not tracked by this store.

Some commands from the original module are not included: module lifecycle
management is not applicable without a module system, GeoIP-dependent
broadcasting is not available, and trust-module administration is not ported.
G-Line hit counts currently match IPv4 CIDR masks against users whose host is
an IP.

## ChanServ details

ChanServ combines user accounts, channel registration, channel access, and
live channel enforcement. The following table lists commands currently
implemented by ChanServ; it excludes commands that are only present in the
original Newserv or are not wired into this project. In ChanServ itself,
`SHOWCOMMANDS` and `HELP` show only commands currently available to the
requesting account, alphabetically sorted with compact command descriptions.
Channel commands are included when the account meets their access requirement on at least one
registered channel. The live-channel commands `REGISTER` and
`USERS` are shown only when they can currently be used. The table below
describes the complete implemented command set; runtime help may show a
smaller set based on your account, channel access, live channel state, and
configuration.

### ChanServ permission levels

The channel access levels are cumulative: `voice` < `halfop` < `op` < `master`
< `founder` < `owner`. “Founder” means the account that registered the
channel; “owner” is an additional access level granted with `GIVEOWNER`.
“ChanServ operator” means a logged-in account with `+o`, `+a`, or `+d`;
“ChanServ staff” means a logged-in account with `+q`, `+h`, `+o`, `+a`, or
`+d`.

| Commands currently implemented | Required rights |
| --- | --- |
| `HELP`, `SHOWCOMMANDS` | No ChanServ account access required. |
| `HELLO`, `AUTH` (`LOGIN`, `IDENTIFY` aliases) | Available while not authenticated. `HELLO` creates an account for the current nick. |
| `WHOAMI`, `WHOIS` | Must be logged in. |
| `NEWPASS` | Must be logged in and provide the current password. |
| `USERFLAGS` | Must be logged in. Self-service changes are limited; viewing or changing another account requires ChanServ operator privileges, with elevated flags further restricted. |
| `REGISTER` | Must be logged in and currently have IRC operator status in the channel. |
| `INFO` | Public unless channel flag `+s` restricts it; restricted info requires channel `op` access. |
| `ACCESS`, `ADDUSER`, `REMOVEUSER` | Must be logged in with channel `master` access to list or change access. Granting `master` requires `founder` or `owner` access. Existing equal-or-higher-ranked users cannot be changed. |
| `CHANLEV` | Must be logged in. Listing access or viewing another user's flags requires `voice` access or the channel `known` flag; viewing your own flags only requires login. Changing another user's flags requires `master` access, except `founder`/`owner` rules for master flags. Self-changes are limited to personal flags and removal of non-punishment access. |
| `GIVEOWNER` | Must be the channel `founder` or an `owner`; target must already be a channel `master`. A second confirmation within five minutes is required. |
| `REQUESTOWNER` | Must be logged in with `master` access, have the highest remaining access, and be in a channel without an existing owner. |
| `INVITE` | Must be logged in and have at least `voice` access or the channel `known` flag. |
| `CHANFLAGS`, `AUTOLIMIT`, `CHANMODE` | Viewing requires `op`; changing requires `master`. Some channel flags are reserved to developer accounts. |
| `WELCOME`, `COMMENT` (`CHANNELCOMMENT` alias) | Viewing requires `op`; setting or clearing requires `master`. |
| `SETTOPIC`, `CLEARTOPIC` | Must have `master` access. ChanServ must also be opped in the channel to apply the change. |
| `OP`, `DEOP` | Must have `op` access to change your own status; changing another member requires `master`. |
| `VOICE`, `DEVOICE` | Must have `voice` access to change your own status; changing another member requires `master`. |
| `ADMIN`, `DEADMIN` | Requires `master` access or higher and `"extendedModes": "true"`. |
| `OWNER`, `DEOWNER` | Requires `founder` or `owner` access and `"extendedModes": "true"`. |
| `HALFOP`, `DEHALFOP` | Requires `op` access or higher and `"extendedModes": "true"`. |
| `DEOPALL`, `DEVOICEALL` | Requires `master` access or the ChanLEV per-user `+t` flag (not the channel-wide `CHANFLAGS +t`). |
| `BAN`, `PERMBAN`, `TEMPBAN` | Must have channel `master` access to add a persistent or temporary ban. |
| `BANLIST` | Must have channel `op` access. |
| `BANDEL`, `UNBAN` | Must have channel `op` access for a live ban; removing a stored persistent or temporary ban requires `master`. |
| `UNBANME` | Must have channel `op` access; ChanServ must be opped to remove matching live bans. |
| `BANCLEAR` | Must have channel `master` access. |
| `USERS` | Must currently be a member of the channel. |
| `REJOIN` | Must have channel `op` access. |
| `DROP` | Only the registered channel founder can drop the registration. |
| `ADDCHAN`, `DELCHAN`, `RENCHAN`, `SUSPENDCHAN`, `UNSUSPENDCHAN` | Must be logged in with ChanServ operator privileges (`+o`, `+a`, or `+d`). |
| `SUSPENDCHANLIST` | Must be logged in with ChanServ staff privileges (`+q`, `+h`, `+o`, `+a`, or `+d`). |

`OWNER`, `DEOWNER`, `ADMIN`, `DEADMIN`, `HALFOP`, and `DEHALFOP` are
implemented but unavailable unless the ChanServ service is configured with
`"extendedModes": "true"`. All other commands in the table are available when
ChanServ is enabled; channel-specific requirements still apply. The extended
status commands also require their target to be on the channel and authenticated
to a ChanServ account.

### Accounts and privileges

`HELLO <email> <email>` creates an account and queues initial login details;
it does not send email itself. `AUTH <account> <password>` authenticates the
current nick, and `NEWPASS` changes the password for an authenticated account.
Passwords are stored as PBKDF2-HMAC-SHA256 hashes.

`WHOAMI` shows the current account and its linked online nicks.
`WHOIS <nick|#account>` shows a registered account and linked online nicks;
other users' flags and email addresses are hidden. Existing network accounts
that match ChanServ accounts are recognized, including users first seen in a
channel burst. With account flag `+n`, ChanServ replies using NOTICE.

Account flags follow the Newserv bit assignments. Supported flags are `+I`
(inactive), `+g` (G-line), `+n` (NOTICE replies), `+q` (staff), `+z`
(suspended), `+o` (operator), `+d` (developer), `+p` (protect), `+h`
(helper), `+a` (admin), `+i` (info), `+G` (delayed G-line), `+L` (no
authentication limit), `+c` (achievements), `+D` (cleanup exempt), and `+T`
(trust). The unsupported `+s` account flag is rejected. Users cannot promote
themselves; account-flag changes are privilege-restricted.

### Channel access and policy

`ACCESS` manages hierarchical channel access levels.
`CHANLEV <#channel> [<account> [<+flags|-flags>]]` manages per-user channel
flags: `+a` auto-op, `+b` ban, `+c` auto-halfop, `+d` deny-op, `+e`
auto-admin, `+f` auto-owner, `+g` auto-voice, `+h` halfop, `+i` info, `+j`
auto-invite, `+k` known, `+m` master, `+n` owner, `+o` op, `+p` protect,
`+q` quiet, `+s` no-info, `+t` topic/bulk-status-clear, `+v` voice, and
`+w` hide-welcome.
Owners manage master access; masters can manage lower-ranked users. Users can
change their own personal flags and remove their own non-punishment access.
Owner promotion requires the time-limited `GIVEOWNER` confirmation flow or an
eligible `REQUESTOWNER` check.

`CHANFLAGS` controls channel-wide settings. New registrations default to
`+ejw`.

| Flag | Behavior |
| --- | --- |
| `+c` | Maintain the spare-slot threshold configured by `AUTOLIMIT`; default 5, allowed range 1–32767 |
| `+e` | Enforce registered channel bans |
| `+f` | Restore the saved topic |
| `+j` | Allow ChanServ to join automatically |
| `+k` | Enforce known-only access |
| `+s` | Restrict channel `INFO` |
| `+t` | Save topic changes |
| `+v` | Voice eligible members |
| `+w` | Enable welcome messages |
| `+z` | Suspend the channel; use `SUSPENDCHAN` and `UNSUSPENDCHAN` to change it |

`+a`, `+b`, `+g`, `+h`, `+i`, and `+p` are also recognized and stored, but
their Newserv behavior is not fully integrated. In particular, channel
achievements (`+h`) and some remaining account-flag integrations are not
ported.

`CHANMODE` stores enforced (`+`) or denied (`-`) channel modes, including
`+k` keys and `+l` limits. Viewing requires op access; changing a policy
requires master access. A fixed `+l`/`-l` policy cannot be combined with
`AUTOLIMIT`. When ChanServ is in the channel, mode changes use `MODE`;
otherwise they use `OPMODE`.

### Moderation, bans, and suspensions

`BAN`/`PERMBAN` adds a persistent ban. `TEMPBAN <#channel> <mask> <duration>
[<reason>]` accepts durations such as `30m`, `2h`, `3d`, `1w`, `1M`, and
combined forms such as `1h30m`. Expired temporary bans are periodically
removed from the live channel when ChanServ has the required channel
privileges.

Suspension uses the channel's `+z` state. The dedicated suspend commands
record the reason and restrict ChanServ's usual automated actions for the
channel. `ADDCHAN`, `DELCHAN`, `RENCHAN`, `SUSPENDCHAN`, and `UNSUSPENDCHAN`
require a ChanServ account with operator, admin, or developer privileges;
`SUSPENDCHANLIST` requires staff access.

### Persistence and compatibility

Accounts, channel registrations, access lists, bans, suspension metadata, and
mode policies persist in SQLite or PostgreSQL. Existing access data is
migrated compatibly, and ChanLEV role values use Newserv's assignments
(`+v=0x1000`, `+o=0x2000`, `+m=0x4000`, `+n=0x8000`, `+h=0x10000`).
Channel registrations, bans, and access data are stored separately so
renaming a channel can preserve its associated records.

To migrate a Newserv PostgreSQL dump (ChanServ, HostServ, OperServ, SpamScan,
and A4Stats), run `python tools/convert_newserv_dump.py dump.sql [out.sql]` and
load the result into an empty JServ database with `psql -1 -f out.sql <db>`.
Plaintext Newserv passwords are replaced by PBKDF2 hashes and SCRAM verifiers.
Newserv tables without a JServ counterpart (auth and ChanLEV history, language
messages, community forum and news) are kept in their original schemas.

With the service option `"extendedModes": "true"`, local services use `+y`
instead of `+o`; when a service joins with operator status, JServ also removes
`+o`. The founder and owner use `+q`, master uses `+a`, and halfop uses `+h`.
Without it, halfop uses `+v`.

## Data storage and mail delivery

ChanServ account creation writes messages to the `jserv_mail_outbox` table for
a separate mail worker. Pending rows have `status = 'pending'`. A worker should
claim a row, increment `attempts`, store delivery failures in `last_error`,
and set `status = 'sent'` and `sent_at` after delivery. Clear `body` after
successful delivery because account-creation messages contain temporary
initial credentials. Email transport is not included in JServ.

## Adding a service

1. Implement `P10Service` for private messages. Override `onNetworkEvent` for
   network lifecycle or channel events, and `onTimer` for periodic work when
   needed.
2. Implement `P10ServiceFactory` to create the service from its
   `ServiceDefinition` and shared `Database`.
3. Register the factory in
   `META-INF/services/net.midiandmore.jserv.P10ServiceFactory`.
4. Add the service's JAR as a dependency and configure its factory `type` in
   the `services` array.

`ServiceContext.networkState()` exposes snapshots of known servers, users, and
channels, including channel topics, modes, and member status.
`ServiceContext.reply(sourceNumeric, message)` sends a private reply from the
service's nick. Replies containing line breaks are rejected to prevent
accidental injection of additional P10 commands.

## Build

Build the runnable JAR:

```shell
mvn clean package
```

## License

JServ is licensed under the GNU General Public License version 2 only
([`GPL-2.0-only`](LICENSE)).
