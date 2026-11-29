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
  OperServ's server list.
- An optional secure WebSocket API (token + password) for real-time network
  events, read-only queries, configured server commands and service
  functions, bound to loopback and disabled by default.
- Sixteen built-in service types, including help, channel recovery, nickname
  history, search, Newserv-compatible IP/CIDR trust policy, and open proxy and
  trojan scanning.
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

### Daemon mode

`--daemon` (or `-d`) starts JServ in the background and returns immediately.
Output goes to `jserv.log` and the process id to `jserv.pid` (removed on
shutdown); change them with `--log-file <path>` and `--pid-file <path>`.
Starting again while the PID file points to a running process is refused.
`--pid-file` can also be used without `--daemon`.

```shell
java -jar target/jserv-1.0-SNAPSHOT-jar-with-dependencies.jar config.json --daemon
```

Stop the daemon with the process id from the PID file (`kill $(cat jserv.pid)`
on Unix, `Stop-Process -Id (Get-Content jserv.pid)` in PowerShell).

## Configuration

The configuration is JSON. The following is a minimal example with OperServ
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
      "type": "operserv",
      "nick": "OperServ",
      "ident": "operserv",
      "account": "OperServ",
      "description": "Network administration",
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
| `connection.numeric` | Case-sensitive two-character P10 server numeric (`A-Z`, `a-z`, `0-9`, `[` or `]`) |
| `connection.ident`, `connection.account` | Identity fields for the local server user |
| `serviceChannel` | Channel eligible service users join together in the local P10 burst; defaults to `#twilightzone` when omitted or empty |
| `services` | Service users and internal command backends; at least one must be enabled |
| `services[].type` | Service factory type, such as `chanserv` |
| `services[].nick`, `ident`, `account`, `description` | Identity and description for registered services; internal backend types keep these required fields but do not register them as IRC users |
| `services[].enabled` | Whether to enable this service or backend; defaults to `true` |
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
  "services": {"OperServ": ["info", "message", "notice"]}
}
```

* `commands.<name>`: `source` is `server` or the nick of an enabled service; JServ prefixes the line with that numeric. `template` is a P10 command (`[A-Z]{1,12}`) followed by arguments. Placeholders: `{server}`, `{source}`, `{now}` and declared params. Every param must be used and is required. A `multiword` param is only allowed as the final `:{name}`. Default patterns: `\S{1,255}` (single token) or `.{1,400}` (multiword); custom patterns use RE2 syntax.
* `services.<Nick>`: allowed function names, or `"*"` for all. The nick must match an enabled, network-registered service's nick, even when the API is disabled.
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
{"id":"3","type":"function","service":"OperServ","function":"message","params":{"target":"#chan","message":"Hi"}}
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

Available on every registered service when allowed: `info`, `message` (target, message), `notice`, `join`, `part`, `kick`, `invite`, `topic`, `modes`, `kill` and `relay` (sends a command as a temporary client and returns the replies, max 100 lines / 10 s). OperServ also exposes NickHistory's `history` function (nick, optional limit 1-50) when the `nickhistory` backend is configured. Send a `capabilities` instruction for exact parameters.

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

Service implementations are registered through Java's `ServiceLoader`. Use
`/msg OperServ HELP` or `SHOWCOMMANDS` for the command list; use
`HELP <command>` for command-specific syntax. The `info`, `echo`, `chanfix`,
`nickhistory`, `search`, and `trusts` entries are internal command backends:
they do not register separate IRC nicks, and their commands run through
OperServ. Their `nick`, `ident`, and `account` fields are optional (they
default to the type) and should be omitted. Keep their configuration entries to
enable those features and set their options. A4Stats retains its own service nick and commands. ChanServ,
HostServ, SpamScan, HelpServ, and Request keep their own commands; SASL remains
a protocol-only service. API function allowlists that still name a former
backend nick are remapped to OperServ; API clients should address OperServ.
NickHistory's `history` API function is exposed there.

| Type | Purpose and current functionality |
| --- | --- |
| `info` | Internal backend for OperServ commands `NETWORK`, `SERVER`, `SERVERLIST`, `USERSTATS`, `VERSION`, `INFOCHANNEL`, and `INFOWHOIS`; the prefixed aliases avoid conflicts with OperServ's own `CHANNEL` and `WHOIS`. |
| `echo` | Internal backend for OperServ command `ECHO <text>` for basic service/API testing. |
| `chanserv` | Account registration and authentication, channel registration/access, channel policy enforcement, moderation, bans, and channel suspensions. See [ChanServ details](#chanserv-details). |
| `hostserv` | `VHOST`, `UHOST`, and `WHOAMI`; registered hosts are available to users with the applicable account privilege. |
| `sasl` | SASL `PLAIN` and `SCRAM-SHA-1`, `SCRAM-SHA-256`, and `SCRAM-SHA-512` authentication against ChanServ accounts. |
| `request` | `REQUESTBOT`, `REQUESTOP`, and `REQUESTSPAMSCAN`, plus operator request-block and statistics commands. |
| `spamscan` | Channel spam and bad-word scanning, optional DNSBL checks, and G-line actions. |
| `operserv` | Newserv `control`-style account, operator, channel, and G-line administration. Some original commands are not ported. |
| `helpserv` | Interactive Newserv-style help menus, configurable support queues, and staff commands. |
| `chanfix` | Internal backend for OperServ commands `FIX` and `SCORE`; tracks operator time and can restore op to a qualified member of an opless channel. |
| `nickhistory` | Internal backend for OperServ commands `NICKWHOWAS` and `HISTORY` for nickname changes and departures observed while JServ is running. |
| `search` | Internal backend for OperServ commands `SEARCH`, `SEARCHNICK`, `SEARCHCHANNEL`, `TGROUP`, and `THASTRUST` for online nicknames, visible channels, and trust matches. |
| `trusts` | Internal backend for OperServ trust administration; continues IP/CIDR matching, IAuth policy, and optional XSB replication. |
| `a4stats` | Separate A4Stats service with channel activity totals, top users, recent topics, and kick history with per-channel privacy. |
| `proxyscan` | Separate ProxyScan service that probes connecting hosts for open proxies and G-Lines them. See [ProxyScan](#proxyscan). |
| `trojanscan` | Separate TrojanScan service whose client swarm watches channels and messages for worm text and G-Lines infected users. See [TrojanScan](#trojanscan). |

### A4Stats

Configure a service with `"type": "a4stats"` and a unique nick (for example
`StatsServ`). IRC operators can enable collection with
`/msg StatsServ ADDCHAN <#channel> [privacy]`; privacy defaults to `1`. A4Stats
only joins a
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
once per minute and using a rolling 30-day score window. Use
`/msg OperServ SCORE <#channel>` to show the top scores.
`/msg OperServ FIX <#channel>` is an explicit request: the requester must be
on an opless channel, the network must not be mid-split, and the highest-scoring current member must meet
`minimumScoreSeconds` (default `300`). Scores identify authenticated users by
account and unauthenticated users by their current nick. This is a lightweight
JServ recovery service, not full Newserv ChanFix parity.

### NickHistory

`/msg OperServ NICKWHOWAS <nick>` shows the latest stored event and
`/msg OperServ HISTORY <nick>` shows up to five. JServ records nick changes and
removals it observes after startup; it does not import history from another
services installation. Records omit
account and host details and expire after `retentionDays` (default `90`).

### Search backend

`/msg OperServ SEARCHNICK <text>` and
`/msg OperServ SEARCHCHANNEL <text>` (or `SEARCH NICK|CHANNEL <text>`) perform
case-insensitive substring searches of current network state. Results are
capped at 20, and secret/private channels are hidden from non-members.
IRC operators can also use `TGROUP <group>` or `THASTRUST` (also available
through `SEARCH`) to find online users matched by TrustServ. `TGROUP` uses the
most-specific matching trust host, matching TrustServ policy selection.

### Trust backend

TrustServ commands are issued to OperServ. Trusts uses Newserv's trust-group
model: IP/CIDR hosts, most-specific
network matching, per-group connection and ident limits, required ident,
per-node limits, unthrottling, expiry, usage metadata, and cleanup flags.
`TRUSTGROUPADD/DEL/MODIFY`, `TRUSTADD/DEL`, `TRUSTHOSTMODIFY`, `TRUSTLIST`,
`TRUSTSPEW`, `TRUSTLOG`, `TRUSTLOGGREP`, `TRUSTCOMMENT`, and
`TRUSTGLINESUGGEST` are available to IRC operators. Developer-only actions
also require an account in `developerAccounts`. `TRUSTLIST` accepts `*` and
`?` wildcards in group-name selectors. `TRUSTGLINESUGGEST` evaluates the full
requested IP/CIDR range. The `TGROUP` and `THASTRUST` commands find
online users by their most-specific matching trust. Use `TRUSTLIST &<qid>` to
look up a group by its `Qwhois` contact, or add `-v` to show group metadata,
including its creator, contact, comment, and usage counters.
When trust CIDRs overlap, policy limits, usage counters, and `TRUSTSPEW` assign
each user only to the group selected by the most-specific matching host.
`TRUSTLIST` also shows the containing trust-host hierarchy; hosts belonging to
other groups are labeled. Child networks are marked with `*` and displayed with
`TRUSTLIST -v`.

Clients introduced by JServ itself, such as the TrojanScan swarm whose clients
borrow the host and address of a real user, use the trust of that user without
counting against it: they are ignored by the node, group, and ident limits,
usage counters, `TRUSTSPEW`, and the `enforcePolicyIrc` G-Lines. This prevents
clone errors and G-Lines against the borrowed address.

Newserv-compatible IAuth checks use the TRUST TCP protocol. Enable it with
`policyEnabled`, set `policyPort` (Newserv's default is `5776`), and add each
authorized client as a service option named `policyServer.<server-name>` with
its shared secret as the value. For example:

```json
{
  "type": "trusts",
  "description": "Newserv-compatible IP/CIDR trust policy",
  "policyEnabled": true,
  "policyServer.iauth.example.net": "use-the-same-secret-as-iauth"
}
```

This is an internal backend definition; it does not register a TrustServ IRC
nick, so no `nick`, `ident`, or `account` is needed. Keep the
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

The optional ChanFix backend can be enabled alongside Request; `REQUESTOP`
retains its existing connection-age and channel-op checks and does not consult ChanFix
scores. Chanstats, Q, and L-based checks are not applicable to this port.

### SpamScan

SpamScan scans channels it has joined and can apply G-lines. Its commands
include `ADDCHAN`, `DELCHAN`, `BADWORD`, and `SCORE`. Configuration options include
`badwordsFile`, `glineBadwordsFile`, `charsFile`, `glineDuration`,
`violationUrl`, and `dnsbl`. Channel registrations and scan-related data are
stored in `jserv_spamscan_*` tables.

### ProxyScan

ProxyScan ports the Newserv `proxyscan` module. Every client that connects is
probed for open proxies; a probe asks the remote proxy to connect back to
ProxyScan's built-in listener, and a host whose proxy relays that connection is
G-Lined (`*@ip`, `glineDuration` seconds, with an `ID` that `SPEW` and
`SHOWKILL` can look up). Hosts that look clean are cached for
`rescaninterval` seconds, hosts with an open proxy for seven times that long;
the cache is saved hourly and by `SAVE`. A host that was seen with an open
proxy and returns after 30 minutes gets a 10-minute G-Line while its known
proxies are re-checked. Probes that connected but got no answer are repeated
up to three times at five-minute intervals.

Only IRC operators can use the service: `STATUS`, `LISTOPEN`, `SAVE`,
`SPEW <ip>`, `SHOWKILL <id>`, `SCAN <ip>`, `SCANFILE`, `SCANNICKS <search>`,
`SHOWCOMMANDS`, and `HELP`. `SCANNICKS` replaces the Newserv `pscan` search
function: it accepts the same nick-search syntax as `NICKWATCH` and scans up to
1000 matching users. Loopback, private, link-local, and multicast addresses are
never scanned.

The service does nothing until `ipv4`, the public address that proxies connect
back to, is set. Options:

| Option | Default | Meaning |
| --- | --- | --- |
| `ipv4` | none | Public IPv4 address of the listener (required) |
| `ipv6` | none | Public IPv6 address of the listener; IPv6 probe types are off without it |
| `port` | `9999` | Listener port; it must be reachable from the Internet |
| `bind4`, `bind6` | `ipv4`, `ipv6` | Local addresses to listen on, for NAT setups |
| `maxscans` | `200` | Concurrent scans (worker threads) |
| `maxqueue` | `100000` | Maximum number of queued scans; further scans are dropped |
| `timeout` | `60` | Seconds to wait for a connection or answer |
| `rescaninterval` | `3600` | Seconds before a clean host is scanned again |
| `glineDuration` | `43200` | G-Line length in seconds |
| `url` | none | Explanation page named in the G-Line reason |
| `scans` | the Newserv list | Comma-separated `type:port` probes; types are `http`, `socks4`, `socks5`, `wingate`, `cisco`, `direct`, `router`, `ext` |
| `magic` | `:proxyscan.jserv 451 * :Register first.` | Line the listener sends; probes look for it in the answer. Set it to your IRCd's `451` reply to make `direct` probes useful |
| `exthost`, `extport` | none | External scanner for the `ext` probe (`SCAN <ip>`, answer `DETECTED`) |
| `scanFile` | `data/doscan.txt` | File for `SCANFILE` (`ip port` per line) |
| `portsFile` | `data/ports.txt` | Optional `ip-or-cidr port` list that is probed aggressively on connect |

Differences from Newserv: scans run in worker threads instead of an event
loop, detections are stored in `jserv_proxyscan_openproxies` and the host cache
in `jserv_proxyscan_hosts` (the module's data files and PostgreSQL table are
not used), `SCANFILE` accepts single addresses only (`portsFile` also accepts CIDR
masks), and IPv6 hosts are G-Lined by host name when a user is still online.

### TrojanScan

TrojanScan ports the Newserv `trojanscan` module. A swarm of fake clients
(75 joining clients and 75 long-term watchers by default, created like the
OperServ patrol clients) cycles through the largest open channels (the
`minchansize` largest, at most `maxchans`), plus configured channels, and
listens for text that matches a phrase of a known worm. Private messages and
notices to the clients, channel messages and notices in channels they are in,
and part reasons anywhere on the network are checked. Matches are reported to
`reportChannel` (`g:` G-Line, `m:` monitored only, `w:` warning, `n:` notice);
for worms that are set to G-Line, the sender is banned for 12 hours times the
number of earlier hits (20 times for epidemic worms, at most 7 days), unless
more than `maxusers` users share the mask, the worm has no removal data, or
the user is an operator or on a services server. The clients answer CTCP
`VERSION` with the `versionreply` setting; operators and staff get a hint that
the client belongs to the swarm.

Worms, phrases, channels, settings, staff, hits, and logs are stored in
`jserv_trojanscan_*` tables. Phrases are case-insensitive RE2 expressions (no
back references or look-around); a first capture group is shown in reports.
Staff are TrojanScan accounts with the flags `+d` developer, `+t` team
leader, `+s` staff, `+w` website, and `+c` cat; the first `HELLO` of an
IRC operator creates a developer. Setting the `rehash` row of
`jserv_trojanscan_settings` to `1` makes TrojanScan reload within a minute.

Commands: `HELLO`, `CHANGELEV`, `DELUSER`, `LISTUSERS`, `WHOIS`, `STATUS`,
`CHANLIST`, `JOIN <#channel>`, `RESCHEDULE`, `REHASH`, `MEW`, `CAT`,
`SHOWCOMMANDS`, and `HELP`. Because there is no web site to edit the data,
website-flagged staff can also use `WORMS`, `PHRASES [wormid]`, `ADDWORM`,
`SETWORM`, `DELWORM`, `ADDPHRASE`, `DELPHRASE`, `ADDCHAN [exempt]`, and `DELCHAN`.
New worms only monitor until `SETWORM <id> gline user|host` and
`SETWORM <id> data <text>` are set. Unmatched private messages are kept in
`jserv_trojanscan_unknownlog` for `unknownLogDays` days.

| Option | Default | Meaning |
| --- | --- | --- |
| `reportChannel` | `#trojanscan` | Channel for reports; TrojanScan joins it |
| `clones`, `watchClones` | `75`, `75` | Number of joining and watching clients |
| `maxchans` | `750` | Channels scanned per cycle |
| `cycletime` | `16000` | Seconds for one cycle; `cycletime / maxchans` must be at least 1 |
| `parttime` | `2600` | Seconds a joining client stays in a channel |
| `minchansize` | `150` | Smallest channel that is scanned (no `+k`, `+i`, or `+r` channels) |
| `maxusers` | `20` | Most users a G-Line mask may hit |
| `url` | none | Page prefix named in the G-Line reason (the worm id is appended) |
| `catFile` | built-in | File for `CAT` |
| `logUnknown`, `unknownLogDays` | `true`, `30` | Keep unmatched private messages |

Differences from Newserv: the clients do not change nicknames, their sign-on
time is the creation time, a Newserv MySQL database is not used (the data
lives in the JServ database), and part reasons that match nothing are not
logged.

### OperServ

OperServ ports the Newserv `control` module. Its command set includes:

- G-lines: `GLINE`, `BLOCK`, `SMARTGLINE`, `UNGLINE`, `DESTROYGLINE`,
  `CLEARCHAN`, `TRUSTGLINE`, `TRUSTUNGLINE`, `GLSTATS`, `GLIST`, `GLINELOG`,
  `GLINEUNDO`, `SYNCGLINES`, `CLEANUPGLINES`, `LOADGLINES`, and `SAVEGLINES`
- Server jupes: `ADDJUPE`, `ACTIVATEJUPE`, `DEACTIVATEJUPE`, and `JUPELIST`
- User and network administration: `HELLO`, `USERFLAGS`, `NOTICEFLAGS`,
  `DELUSER`, `LISTUSERS`, `STATUS`, `WHOIS`, `CHANNEL`, `KILL`, `KICK`,
  `SPEW`, `SPEWCHAN`, and `COMPARE`
- Broadcasts: `BROADCAST`, `OBROADCAST`, `MBROADCAST`, and `SBROADCAST`
- Help: `SHOWCOMMANDS` and `HELP`

The following Newserv modules are available as OperServ commands too:

| Newserv module | OperServ commands | Notes |
| --- | --- | --- |
| `regexgline` | `REGEXGLINE`, `REGEXDELGLINE`, `REGEXGLIST`, `REGEXSPEW`, `REGEXIDLOOKUP`, `REGEXRESCAN` | Patterns use RE2 syntax (no back references or look-around) and match `nick!user@host<CR>realname`. Classes `drone`, `proxy`, `spam`, `other`, and `reservednick`; types 1-6 (instant/delayed user@host G-Line, *@host G-Line, kill). Stored in `jserv_regexglines`. Options: `regexMaxCasualties` (`5000`), `regexMaxSpew` (`300`), `regexExpiryTime` (`1800` seconds), and `regexMaxPerGline` (`5`). |
| `nickwatch` | `NICKWATCH`, `NICKUNWATCH`, `NICKWATCHES` | Watches use a small S-expression filter language modelled on Newserv's nicksearch, for example `(and (host *.example.com) (not (authname)))`. Functions: `and`, `or`, `not`, `match`, `regex`, `eq`, `lt`, `gt`, `length`, `cidr`, `ipvsix`, `channel`, and the user attributes `nick`, `ident`, `host`, `realname`, `away`, `authname`, `authid`, `authts`, `timestamp`, `age`, `ip`, `modes`, `channels`, `server`, and `hostmask`. Watches live in memory, last at most seven days, and report hits to operators with the `h` notice flag. |
| `splitlist` | `SPLITLIST`, `SPLITLISTRELAY`, `SPLITADD`, `SPLITDEL` | Splits are tracked while JServ runs; they are not persisted. |
| `patrol` | `PATROLJOIN`, `PATROLPART`, `PATROLLIST` | Patrol clients borrow host, ident, and realname pieces from existing users and are replaced every 15 minutes. |
| `fakeusers` | `FAKEUSER`, `FAKELIST`, `FAKEKILL` | Fake users are stored in `jserv_fakeusers`, reconnect after a kill, and are removed when killed twice within a minute. |
| `rbl` | `LOOKUPRBL`, `LISTRBL` | Configure `rbl.zonefile.<name>` (zone file path, reloaded every five minutes) and `rbl.dns.<name>` (DNSBL zone) options. Zone file RBL hits are added to `WHOIS`. |
| `clonehistogram`, `nsmstats`, `chanprofile`, `numerictracker`, `signontracker` | `CLONEHISTOGRAM`, `CHANHISTOGRAM`, `NSMHISTOGRAM`, `CHANPROFILES`, `LISTNUMERICS`, `LISTNOSIGNONUSERS` | `NSMHISTOGRAM` reports the JVM memory pools because JServ has no NSMalloc pools. Server numerics are stored in `jserv_numerics`. |
| `chanstats` | `CHANSTATS`, `CHANSEARCH`, `CHANNELHISTOGRAM`, `USERHISTOGRAM`, `EXPIRECHECK`, `CHANSTATSSAVE` | Channel sizes are sampled every six minutes and kept for 14 days in `jserv_chanstats`. |
| `whowas` | `WHOWAS`, `WHOWASCHASE` | Keeps the last `whowasRecords` (default `10000`) quits, kills, and nick changes in memory. |
| `horse`, `carrot`, `facepalm` | `HORSE`, `CARROT`, `FACEPALM` | Available to every IRC operator. |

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
broadcasting is not available, and the remaining trust-module administration
is handled by TrustServ. `TRUSTGLINE` only covers the IPv4 hosts of a trust
group. G-Line hit counts currently match IPv4 CIDR masks against users whose
host is an IP.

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
