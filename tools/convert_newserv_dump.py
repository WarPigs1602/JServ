#!/usr/bin/env python3
"""Converts a Newserv/Quakenet pg_dump into a PostgreSQL script for JServ.

The output contains
  * the JServ tables (ChanServ, HostServ, OperServ, SpamScan, A4Stats) with all
    data that has a JServ counterpart, written as plain INSERT statements;
  * the Newserv tables JServ has no counterpart for (auth/ChanLEV history,
    language messages, community forum and news) in their original schemas.

Plaintext Newserv passwords are replaced by JServ's PBKDF2 hashes and SCRAM
verifiers; no plaintext password is written.

Usage: convert_newserv_dump.py <dump.sql> [<output.sql>]
"""
import base64
import hashlib
import os
import re
import sys

PASSWORD_ITERATIONS = 310_000
SCRAM_ITERATIONS = 4096
SCRAM_HASHES = (("SHA-1", "sha1", 20), ("SHA-256", "sha256", 32), ("SHA-512", "sha512", 64))

CHANLEV_VOICE = 1 << 12
CHANLEV_OP = 1 << 13
CHANLEV_MASTER = 1 << 14
CHANLEV_OWNER = 1 << 15
CHANLEV_HALFOP = 1 << 16
STORED_VOICE, STORED_OP, STORED_MASTER, STORED_FOUNDER, STORED_HALFOP, STORED_OWNER = 1, 2, 3, 4, 5, 6

# Same order as ChanServService.CHANNEL_MODE_ORDER; Newserv CHANMODE_* bits ascend in this order.
CHANNEL_MODE_ORDER = "ntspilkmcCrDuNMTRKjH"
MODE_KEY, MODE_LIMIT = "k", "l"

LEGACY_CHANSERV_TABLES = ("authhistory", "chanlevhistory", "languages", "messages")
LEGACY_SCHEMAS = ("community_forum", "community_news")

DDL = """
CREATE TABLE IF NOT EXISTS jserv_chanserv_users (
  username_key VARCHAR(255) PRIMARY KEY,
  username VARCHAR(255) NOT NULL,
  email VARCHAR(320) NOT NULL,
  password_salt VARCHAR(128) NOT NULL,
  password_hash VARCHAR(128) NOT NULL,
  created_at BIGINT NOT NULL,
  activated BIGINT NOT NULL DEFAULT 1,
  user_id BIGINT,
  flags BIGINT NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS jserv_chanserv_channels (
  channel_key VARCHAR(255) PRIMARY KEY,
  channel_name VARCHAR(255) NOT NULL,
  founder VARCHAR(255) NOT NULL,
  registered_at BIGINT NOT NULL,
  channel_flags BIGINT NOT NULL,
  suspended_by VARCHAR(255) NOT NULL DEFAULT '',
  suspend_reason TEXT NOT NULL DEFAULT '',
  suspended_at BIGINT NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS jserv_chanserv_access (
  channel_key VARCHAR(255) NOT NULL,
  username_key VARCHAR(255) NOT NULL,
  username VARCHAR(255) NOT NULL,
  access_level INTEGER NOT NULL,
  access_flags BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (channel_key, username_key),
  FOREIGN KEY (channel_key) REFERENCES jserv_chanserv_channels(channel_key) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS jserv_chanserv_mode_policies (
  channel_key VARCHAR(255) PRIMARY KEY,
  forced_modes VARCHAR(64) NOT NULL,
  denied_modes VARCHAR(64) NOT NULL,
  mode_key VARCHAR(255) NOT NULL,
  mode_limit INTEGER,
  FOREIGN KEY (channel_key) REFERENCES jserv_chanserv_channels(channel_key) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS jserv_chanserv_channel_settings (
  channel_key VARCHAR(255) PRIMARY KEY,
  welcome TEXT NOT NULL DEFAULT '',
  comment TEXT NOT NULL DEFAULT '',
  topic TEXT NOT NULL DEFAULT '',
  autolimit INTEGER NOT NULL DEFAULT 5,
  FOREIGN KEY (channel_key) REFERENCES jserv_chanserv_channels(channel_key) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS jserv_chanserv_bans (
  channel_key VARCHAR(255) NOT NULL,
  mask_key VARCHAR(255) NOT NULL,
  mask VARCHAR(255) NOT NULL,
  set_by VARCHAR(255) NOT NULL,
  reason VARCHAR(300) NOT NULL,
  created_at BIGINT NOT NULL,
  expires_at BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (channel_key, mask_key),
  FOREIGN KEY (channel_key) REFERENCES jserv_chanserv_channels(channel_key) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS jserv_chanserv_scram (
  username_key VARCHAR(255) NOT NULL,
  hash VARCHAR(16) NOT NULL,
  salt VARCHAR(64) NOT NULL,
  iterations INTEGER NOT NULL,
  salted_password VARCHAR(128) NOT NULL,
  PRIMARY KEY (username_key, hash)
);
CREATE TABLE IF NOT EXISTS jserv_chanserv_migrations (
  migration_key VARCHAR(100) PRIMARY KEY
);
CREATE TABLE IF NOT EXISTS jserv_hostserv_hosts (
  username_key VARCHAR(255) PRIMARY KEY,
  ident VARCHAR(10) NOT NULL,
  host VARCHAR(63) NOT NULL,
  changed_at BIGINT NOT NULL
);
CREATE TABLE IF NOT EXISTS jserv_operserv_users (
  account_key VARCHAR(64) PRIMARY KEY,
  account VARCHAR(64) NOT NULL,
  flags BIGINT NOT NULL DEFAULT 0,
  noticelevel BIGINT NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS jserv_spamscan_channels (
  channel VARCHAR(255) PRIMARY KEY,
  lax BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE TABLE IF NOT EXISTS jserv_spamscan_reasons (
  id SERIAL PRIMARY KEY,
  reason VARCHAR(255)
);
CREATE TABLE IF NOT EXISTS jserv_a4stats_channels (
  channel_key VARCHAR(64) PRIMARY KEY,
  name VARCHAR(64) NOT NULL,
  active INTEGER NOT NULL,
  privacy INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS jserv_a4stats_users (
  channel_key VARCHAR(64) NOT NULL,
  identity_key VARCHAR(128) NOT NULL,
  account_name VARCHAR(128) NOT NULL,
  account_id BIGINT NOT NULL,
  current_nick VARCHAR(64) NOT NULL,
  first_seen BIGINT NOT NULL,
  seen BIGINT NOT NULL,
  lines BIGINT NOT NULL,
  chars BIGINT NOT NULL,
  words BIGINT NOT NULL,
  actions BIGINT NOT NULL,
  happy BIGINT NOT NULL DEFAULT 0,
  sad BIGINT NOT NULL DEFAULT 0,
  caps BIGINT NOT NULL DEFAULT 0,
  highlights BIGINT NOT NULL DEFAULT 0,
  slaps BIGINT NOT NULL DEFAULT 0,
  slapped BIGINT NOT NULL DEFAULT 0,
  rating BIGINT NOT NULL DEFAULT 0,
  questions BIGINT NOT NULL,
  yelling BIGINT NOT NULL,
  foul BIGINT NOT NULL DEFAULT 0,
  monologues BIGINT NOT NULL DEFAULT 0,
  ops BIGINT NOT NULL,
  deops BIGINT NOT NULL,
  kicks BIGINT NOT NULL,
  kicked BIGINT NOT NULL,
  last_activity BIGINT NOT NULL,
  last_message VARCHAR(512) NOT NULL,
  quote VARCHAR(512) NOT NULL,
  PRIMARY KEY (channel_key, identity_key)
);
CREATE INDEX IF NOT EXISTS jserv_a4stats_users_top ON jserv_a4stats_users (channel_key, lines);
CREATE TABLE IF NOT EXISTS jserv_a4stats_hours (
  channel_key VARCHAR(64) NOT NULL,
  identity_key VARCHAR(128) NOT NULL,
  hour INTEGER NOT NULL,
  lines BIGINT NOT NULL,
  PRIMARY KEY (channel_key, identity_key, hour)
);
CREATE TABLE IF NOT EXISTS jserv_a4stats_topics (
  id SERIAL PRIMARY KEY,
  channel_key VARCHAR(64) NOT NULL,
  timestamp BIGINT NOT NULL,
  set_by VARCHAR(128) NOT NULL,
  topic VARCHAR(512) NOT NULL
);
CREATE INDEX IF NOT EXISTS jserv_a4stats_topics_recent ON jserv_a4stats_topics (channel_key, timestamp);
CREATE TABLE IF NOT EXISTS jserv_a4stats_kicks (
  id SERIAL PRIMARY KEY,
  channel_key VARCHAR(64) NOT NULL,
  timestamp BIGINT NOT NULL,
  kicker VARCHAR(128) NOT NULL,
  victim VARCHAR(128) NOT NULL,
  reason VARCHAR(256) NOT NULL
);
CREATE INDEX IF NOT EXISTS jserv_a4stats_kicks_recent ON jserv_a4stats_kicks (channel_key, timestamp);
CREATE TABLE IF NOT EXISTS jserv_a4stats_relations (
  channel_key VARCHAR(64) NOT NULL,
  first_key VARCHAR(128) NOT NULL,
  first_name VARCHAR(128) NOT NULL,
  second_key VARCHAR(128) NOT NULL,
  second_name VARCHAR(128) NOT NULL,
  score BIGINT NOT NULL,
  last_seen BIGINT NOT NULL,
  PRIMARY KEY (channel_key, first_key, second_key)
);
CREATE INDEX IF NOT EXISTS jserv_a4stats_relations_top ON jserv_a4stats_relations (channel_key, score);
"""

warnings = []


def warn(message):
    warnings.append(message)
    print("WARNING: " + message, file=sys.stderr)


# --------------------------------------------------------------------- parsing

ESCAPES = {"b": "\b", "f": "\f", "n": "\n", "r": "\r", "t": "\t", "v": "\v"}


def copy_unescape(value):
    if value == "\\N":
        return None
    if "\\" not in value:
        return value
    out, i = [], 0
    while i < len(value):
        char = value[i]
        if char != "\\" or i + 1 >= len(value):
            out.append(char)
            i += 1
            continue
        nxt = value[i + 1]
        octal = re.match(r"[0-7]{1,3}", value[i + 1:])
        hexa = re.match(r"[0-9A-Fa-f]{1,2}", value[i + 2:]) if nxt == "x" else None
        if nxt in ESCAPES:
            out.append(ESCAPES[nxt])
            i += 2
        elif octal:
            out.append(chr(int(octal.group(0), 8)))
            i += 1 + len(octal.group(0))
        elif hexa:
            out.append(chr(int(hexa.group(0), 16)))
            i += 2 + len(hexa.group(0))
        else:
            out.append(nxt)
            i += 2
    return "".join(out)


class Block:
    def __init__(self, name, kind, schema, body):
        self.name, self.kind, self.schema, self.body = name, kind, schema, body


def parse_dump(path):
    with open(path, encoding="utf-8", newline="") as handle:
        text = handle.read().replace("\r\n", "\n")
    header = re.compile(r"^--\n-- (?:Data for )?Name: (.*?); Type: (.*?); Schema: (.*?); Owner: .*\n--\n", re.M)
    matches = list(header.finditer(text))
    blocks = []
    for index, match in enumerate(matches):
        end = matches[index + 1].start() if index + 1 < len(matches) else len(text)
        blocks.append(Block(match.group(1), match.group(2), match.group(3), text[match.end():end]))
    tables = {}
    for block in blocks:
        if block.kind != "TABLE DATA":
            continue
        copy = re.match(r"\s*COPY (\S+) \((.*?)\) FROM stdin;\n(.*?)\n?\\\.\n", block.body, re.S)
        if not copy:
            raise ValueError("Unparseable data block: " + block.name)
        rows = []
        for line in copy.group(3).split("\n") if copy.group(3) else []:
            rows.append([copy_unescape(field) for field in line.split("\t")])
        columns = [column.strip().strip('"') for column in copy.group(2).split(",")]
        tables[copy.group(1)] = (columns, rows)
    return blocks, tables


def load(tables, name):
    columns, rows = tables.get(name, ([], []))
    return (dict(zip(columns, row)) for row in rows)


# ------------------------------------------------------------------ SQL output

def literal(value):
    if value is None:
        return "NULL"
    if isinstance(value, bool):
        return "TRUE" if value else "FALSE"
    if isinstance(value, int):
        return str(value)
    text = str(value).replace("\x00", "")
    if "\\" in text or any(ord(char) < 0x20 for char in text):
        escaped = []
        for char in text:
            if char == "\\":
                escaped.append("\\\\")
            elif char == "'":
                escaped.append("''")
            elif ord(char) < 0x20:
                escaped.append("\\x%02x" % ord(char))
            else:
                escaped.append(char)
        return "E'" + "".join(escaped) + "'"
    return "'" + text.replace("'", "''") + "'"


class Output:
    def __init__(self):
        self.lines = []
        self.counts = {}

    def raw(self, text):
        self.lines.append(text)

    def insert(self, table, columns, values):
        self.counts[table] = self.counts.get(table, 0) + 1
        self.lines.append("INSERT INTO %s (%s) VALUES (%s);" % (
            table, ", ".join(columns), ", ".join(literal(value) for value in values)))


# ----------------------------------------------------------------- conversions

def account_key(value):
    return value.lower().replace("[", "{").replace("]", "}").replace("\\", "|").replace("^", "~")


def to_int(value, default=0):
    return default if value in (None, "") else int(value)


def clip(value, length):
    return (value or "")[:length]


def password_hash(password):
    salt = os.urandom(16)
    derived = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, PASSWORD_ITERATIONS, 32)
    return base64.b64encode(salt).decode(), base64.b64encode(derived).decode()


def scram_rows(password):
    for name, algorithm, length in SCRAM_HASHES:
        salt = os.urandom(18)
        salted = hashlib.pbkdf2_hmac(algorithm, password.encode("utf-8"), salt, SCRAM_ITERATIONS, length)
        yield name, base64.b64encode(salt).decode(), SCRAM_ITERATIONS, base64.b64encode(salted).decode()


def mode_letters(bits):
    return "".join(letter for index, letter in enumerate(CHANNEL_MODE_ORDER) if bits >> index & 1)


def stored_level(flags, founder):
    if flags & CHANLEV_OWNER:
        return STORED_FOUNDER if founder else STORED_OWNER
    if flags & CHANLEV_MASTER:
        return STORED_MASTER
    if flags & CHANLEV_OP:
        return STORED_OP
    if flags & CHANLEV_HALFOP:
        return STORED_HALFOP
    return STORED_VOICE if flags & CHANLEV_VOICE else 0


def convert_chanserv(tables, out):
    users = {}
    out.raw("-- ChanServ accounts (Newserv passwords re-hashed with PBKDF2, SCRAM verifiers derived)")
    for row in load(tables, "chanserv.users"):
        uid, name = int(row["id"]), row["username"]
        password = row["password"] or ""
        users[uid] = name
        if password:
            salt, digest = password_hash(password)
        else:
            warn("account %s has an empty password; storing an unusable hash" % name)
            salt, digest = password_hash(base64.b64encode(os.urandom(24)).decode())
        out.insert("jserv_chanserv_users",
                   ["username_key", "username", "email", "password_salt", "password_hash",
                    "created_at", "activated", "user_id", "flags"],
                   [account_key(name), name, row["email"] or "", salt, digest,
                    to_int(row["created"]), 1, uid, to_int(row["flags"])])
        if password:
            for hash_name, scram_salt, iterations, salted in scram_rows(password):
                out.insert("jserv_chanserv_scram",
                           ["username_key", "hash", "salt", "iterations", "salted_password"],
                           [account_key(name), hash_name, scram_salt, iterations, salted])

    out.raw("-- Registered channels")
    channels, founders = {}, {}
    for row in load(tables, "chanserv.channels"):
        cid, name = int(row["id"]), row["name"]
        founder = users.get(int(row["founder"]))
        if founder is None:
            warn("channel %s skipped: founder id %s does not exist" % (name, row["founder"]))
            continue
        key = account_key(name)
        channels[cid], founders[cid] = (key, name), founder
        suspended_by = users.get(to_int(row["suspendby"]), "")
        out.insert("jserv_chanserv_channels",
                   ["channel_key", "channel_name", "founder", "registered_at", "channel_flags",
                    "suspended_by", "suspend_reason", "suspended_at"],
                   [key, name, founder, to_int(row["created"]), to_int(row["flags"]),
                    suspended_by, row["suspendreason"] or "", to_int(row["suspendtime"])])
        autolimit = to_int(row["autolimit"], 5)
        if not 1 <= autolimit <= 32767:
            warn("channel %s has invalid autolimit %d; using 5" % (name, autolimit))
            autolimit = 5
        out.insert("jserv_chanserv_channel_settings",
                   ["channel_key", "welcome", "comment", "topic", "autolimit"],
                   [key, row["welcome"] or "", row["comment"] or "", row["topic"] or "", autolimit])
        mode_key, limit = row["chankey"] or "", to_int(row["chanlimit"])
        forced = mode_letters(to_int(row["forcemodes"]))
        denied = mode_letters(to_int(row["denymodes"]))
        if MODE_KEY in forced and not mode_key:
            warn("channel %s forces +k without a key; dropping the mode" % name)
            forced = forced.replace(MODE_KEY, "")
        if MODE_LIMIT in forced and not 1 <= limit < 65535:
            warn("channel %s forces +l without a valid limit; dropping the mode" % name)
            forced = forced.replace(MODE_LIMIT, "")
        if forced or denied:
            out.insert("jserv_chanserv_mode_policies",
                       ["channel_key", "forced_modes", "denied_modes", "mode_key", "mode_limit"],
                       [key, forced, denied, mode_key if MODE_KEY in forced else "",
                        limit if MODE_LIMIT in forced else None])

    out.raw("-- Channel access (ChanLEV)")
    seen = set()
    for row in load(tables, "chanserv.chanusers"):
        cid, uid = int(row["channelid"]), int(row["userid"])
        if cid not in channels:
            warn("ChanLEV entry for unknown channel id %d skipped" % cid)
            continue
        if uid not in users:
            warn("ChanLEV entry for unknown account id %d on %s skipped" % (uid, channels[cid][1]))
            continue
        flags = to_int(row["flags"])
        level = stored_level(flags, users[uid].lower() == founders[cid].lower())
        if level == 0 and flags == 0:
            continue
        identity = (channels[cid][0], account_key(users[uid]))
        if identity in seen:
            warn("duplicate ChanLEV entry %s/%s skipped" % (channels[cid][1], users[uid]))
            continue
        seen.add(identity)
        out.insert("jserv_chanserv_access",
                   ["channel_key", "username_key", "username", "access_level", "access_flags"],
                   [identity[0], identity[1], users[uid], level, flags])

    out.raw("-- Channel bans")
    seen = set()
    for row in load(tables, "chanserv.bans"):
        cid = int(row["channelid"])
        if cid not in channels:
            warn("ban %s for unknown channel id %d skipped" % (row["hostmask"], cid))
            continue
        identity = (channels[cid][0], account_key(row["hostmask"]))
        if identity in seen:
            continue
        seen.add(identity)
        out.insert("jserv_chanserv_bans",
                   ["channel_key", "mask_key", "mask", "set_by", "reason", "created_at", "expires_at"],
                   [identity[0], identity[1], row["hostmask"], users.get(to_int(row["userid"]), ""),
                    clip(row["reason"], 300), 0, to_int(row["expiry"])])

    out.raw("-- HostServ virtual hosts")
    for row in load(tables, "hostserv.hosts"):
        uid = to_int(row["uid"])
        if uid not in users:
            warn("virtual host for unknown account id %d skipped" % uid)
            continue
        out.insert("jserv_hostserv_hosts", ["username_key", "ident", "host", "changed_at"],
                   [account_key(users[uid]), clip(row["ident"], 10), clip(row["host"], 63),
                    to_int(row["timestamp"])])

    # Flags already use the current ChanLEV bit assignments, so JServ must not remap them again.
    out.insert("jserv_chanserv_migrations", ["migration_key"], ["chanlev_roles_newserv_bits_v1"])


def convert_operserv(tables, out):
    out.raw("-- OperServ users")
    seen = set()
    for row in load(tables, "noperserv.users"):
        key = row["authname"].lower()
        if key in seen:
            continue
        seen.add(key)
        out.insert("jserv_operserv_users", ["account_key", "account", "flags", "noticelevel"],
                   [key, row["authname"], to_int(row["flags"]), to_int(row["noticelevel"])])


def convert_spamscan(tables, out):
    out.raw("-- SpamScan channels and reasons")
    lax = {}
    for row in load(tables, "spamscan.channels"):
        if row["channel"]:
            key = row["channel"].lower()
            lax[key] = lax.get(key, False) or row["lax"] == "t"
    for row in load(tables, "spamscan.lax_channels"):
        if row["channel"]:
            lax[row["channel"].lower()] = True
    for channel, is_lax in lax.items():
        out.insert("jserv_spamscan_channels", ["channel", "lax"], [channel, is_lax])
    highest = 0
    for row in load(tables, "spamscan.id"):
        highest = max(highest, int(row["id"]))
        out.insert("jserv_spamscan_reasons", ["id", "reason"], [int(row["id"]), clip(row["reason"], 255)])
    if highest:
        out.raw("SELECT setval(pg_get_serial_sequence('jserv_spamscan_reasons', 'id'), %d);" % highest)


def identity_key(account_id, account):
    if to_int(account_id) > 0:
        return "id:%d" % int(account_id)
    return "account:" + (account or "").lower()


def convert_a4stats(tables, out):
    out.raw("-- A4Stats")
    names = {}
    for row in load(tables, "a4stats.channels"):
        if to_int(row["deleted"]):
            continue
        names[int(row["id"])] = row["name"]
        out.insert("jserv_a4stats_channels", ["channel_key", "name", "active", "privacy"],
                   [row["name"].lower(), clip(row["name"], 64), to_int(row["active"], 1),
                    to_int(row["privacy"], 1)])

    columns = ["channel_key", "identity_key", "account_name", "account_id", "current_nick", "first_seen",
               "seen", "lines", "chars", "words", "actions", "happy", "sad", "caps", "highlights", "slaps",
               "slapped", "rating", "questions", "yelling", "foul", "monologues", "ops", "deops", "kicks",
               "kicked", "last_activity", "last_message", "quote"]
    hours, seen = [], set()
    for row in load(tables, "a4stats.users"):
        cid = to_int(row["channelid"])
        if cid not in names:
            continue
        key = names[cid].lower()
        who = identity_key(row["accountid"], row["account"])
        if (key, who) in seen:
            warn("duplicate A4Stats user %s in %s skipped" % (who, names[cid]))
            continue
        seen.add((key, who))
        account = row["account"] or ""
        last_seen = to_int(row["seen"])
        out.insert("jserv_a4stats_users", columns,
                   [key, who, clip(account, 128), to_int(row["accountid"]), clip(row["curnick"] or account, 64),
                    to_int(row["firstseen"]), last_seen, to_int(row["lines"]), to_int(row["chars"]),
                    to_int(row["words"]), to_int(row["actions"]), to_int(row["mood_happy"]),
                    to_int(row["mood_sad"]), to_int(row["caps"]), to_int(row["highlights"]),
                    to_int(row["slaps"]), to_int(row["slapped"]), to_int(row["rating"]),
                    to_int(row["questions"]), to_int(row["yelling"]), to_int(row["foul"]),
                    to_int(row["skitzo"]), to_int(row["ops"]), to_int(row["deops"]), to_int(row["kicks"]),
                    to_int(row["kicked"]), last_seen, clip(row["last"], 512), clip(row["quote"], 512)])
        for hour in range(24):
            lines = to_int(row["h%d" % hour])
            if lines > 0:
                hours.append([key, who, hour, lines])
    for values in hours:
        out.insert("jserv_a4stats_hours", ["channel_key", "identity_key", "hour", "lines"], values)

    for row in load(tables, "a4stats.topics"):
        if to_int(row["channelid"]) in names:
            out.insert("jserv_a4stats_topics", ["channel_key", "timestamp", "set_by", "topic"],
                       [names[to_int(row["channelid"])].lower(), to_int(row["timestamp"]),
                        clip(row["setby"], 128), clip(row["topic"], 512)])
    for row in load(tables, "a4stats.kicks"):
        if to_int(row["channelid"]) in names:
            out.insert("jserv_a4stats_kicks", ["channel_key", "timestamp", "kicker", "victim", "reason"],
                       [names[to_int(row["channelid"])].lower(), to_int(row["timestamp"]),
                        clip(row["kicker"], 128), clip(row["victim"], 128), clip(row["reason"], 256)])

    relations = {}
    for row in load(tables, "a4stats.relations"):
        cid = to_int(row["channelid"])
        if cid not in names:
            continue
        first = (identity_key(row["firstid"], row["first"]), clip(row["first"], 128))
        second = (identity_key(row["secondid"], row["second"]), clip(row["second"], 128))
        if first[0] > second[0]:
            first, second = second, first
        key = (names[cid].lower(), first[0], second[0])
        score, seen_at = to_int(row["score"], 1), to_int(row["seen"])
        previous = relations.get(key)
        relations[key] = (first[1], second[1], score + (previous[2] if previous else 0),
                          max(seen_at, previous[3] if previous else 0))
    for (channel, first_key, second_key), (first_name, second_name, score, seen_at) in relations.items():
        out.insert("jserv_a4stats_relations",
                   ["channel_key", "first_key", "first_name", "second_key", "second_name", "score", "last_seen"],
                   [channel, first_key, first_name, second_key, second_name, score, seen_at])


def convert_legacy(blocks, tables, out):
    out.raw("-- Newserv data without a JServ counterpart, kept in its original schemas")
    pattern = re.compile(r"\bchanserv\.(%s)\b" % "|".join(LEGACY_CHANSERV_TABLES))

    def wanted(block):
        if block.kind == "SCHEMA":
            return block.name in LEGACY_SCHEMAS or block.name == "chanserv"
        if block.schema in LEGACY_SCHEMAS:
            return block.kind != "SEQUENCE SET" or "setval" in block.body
        if block.schema != "chanserv" or block.kind in ("FUNCTION", "SEQUENCE SET"):
            return False
        return block.name.split(" ")[0] in LEGACY_CHANSERV_TABLES or bool(pattern.search(block.body))

    for block in blocks:
        if not wanted(block):
            continue
        if block.kind == "TABLE DATA":
            qualified = re.match(r"\s*COPY (\S+)", block.body).group(1)
            columns, rows = tables[qualified]
            if rows:
                out.raw("-- Data: " + qualified)
            quoted = ['"%s"' % column if column in ("timestamp", "numeric") else column for column in columns]
            for row in rows:
                out.insert(qualified, quoted, row)
            continue
        body = re.sub(r"^ALTER \w+ [^\n]* OWNER TO [^\n]*;\n", "", block.body, flags=re.M)
        body = re.sub(r"^\\.*\n", "", body, flags=re.M)
        if block.kind == "SCHEMA":
            body = body.replace("CREATE SCHEMA ", "CREATE SCHEMA IF NOT EXISTS ", 1)
        out.raw(body.strip("\n"))


def main(argv):
    if len(argv) < 2:
        print(__doc__)
        return 2
    source = argv[1]
    target = argv[2] if len(argv) > 2 else os.path.splitext(source)[0] + "_jserv.sql"
    blocks, tables = parse_dump(source)
    out = Output()
    convert_chanserv(tables, out)
    convert_operserv(tables, out)
    convert_spamscan(tables, out)
    convert_a4stats(tables, out)
    jserv_lines, out.lines = out.lines, []
    convert_legacy(blocks, tables, out)

    with open(target, "w", encoding="utf-8", newline="\n") as handle:
        handle.write("-- JServ PostgreSQL import converted from a Newserv dump.\n"
                     "-- Run once against an empty database, e.g.: psql -1 -f %s <database>\n"
                     "BEGIN;\n" % os.path.basename(target))
        handle.write(DDL)
        handle.write("\n".join(jserv_lines) + "\n\n")
        handle.write("\n".join(out.lines) + "\n\nCOMMIT;\n")
    print("Written %s" % target)
    for table, count in sorted(out.counts.items()):
        print("  %-36s %d rows" % (table, count))
    print("%d warning(s)" % len(warnings))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
