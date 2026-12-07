"""Durable storage for opaque Submarine group envelopes.

A service adapter must supply authenticated account identities and authorized
membership transitions. This module has no network listener or private keys.
"""

import sqlite3
from dataclasses import dataclass


@dataclass(frozen=True)
class Publication:
    event_id: str
    epoch: int
    ciphertext: bytes


@dataclass(frozen=True)
class Entry:
    position: int
    author: str
    publication: Publication


class GroupJournal:
    def __init__(self, path):
        self.db = sqlite3.connect(path, isolation_level=None)
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA synchronous=FULL")
        self.db.execute("PRAGMA foreign_keys=ON")
        self.db.executescript("""
            CREATE TABLE IF NOT EXISTS journal_group (
                id TEXT PRIMARY KEY, epoch INTEGER NOT NULL, last_position INTEGER NOT NULL
            ) WITHOUT ROWID;
            CREATE TABLE IF NOT EXISTS journal_member (
                group_id TEXT NOT NULL REFERENCES journal_group(id),
                account TEXT NOT NULL, after_position INTEGER NOT NULL,
                PRIMARY KEY (group_id, account)
            ) WITHOUT ROWID;
            CREATE TABLE IF NOT EXISTS journal_entry (
                group_id TEXT NOT NULL REFERENCES journal_group(id),
                position INTEGER NOT NULL, author TEXT NOT NULL, event_id TEXT NOT NULL,
                epoch INTEGER NOT NULL, ciphertext BLOB NOT NULL,
                PRIMARY KEY (group_id, position), UNIQUE (group_id, author, event_id)
            ) WITHOUT ROWID;
        """)

    def close(self):
        self.db.close()

    def set_members(self, group_id, epoch, members):
        """Apply a membership decision already verified by the service adapter."""
        members = set(members)
        if not 1 <= len(members) <= 1000 or epoch < 1:
            raise ValueError("invalid membership")
        self.db.execute("BEGIN IMMEDIATE")
        try:
            current = self.db.execute(
                "SELECT epoch,last_position FROM journal_group WHERE id=?", (group_id,)
            ).fetchone()
            if current is None:
                if epoch != 1:
                    raise ValueError("first epoch must be one")
                self.db.execute("INSERT INTO journal_group VALUES (?,1,0)", (group_id,))
                position = 0
            else:
                previous_epoch, position = current
                if epoch != previous_epoch + 1:
                    raise ValueError("membership epoch out of sequence")
                self.db.execute("UPDATE journal_group SET epoch=? WHERE id=?", (epoch, group_id))
            previous = {row[0] for row in self.db.execute(
                "SELECT account FROM journal_member WHERE group_id=?", (group_id,)
            )}
            self.db.executemany("DELETE FROM journal_member WHERE group_id=? AND account=?",
                                ((group_id, account) for account in previous - members))
            self.db.executemany("INSERT INTO journal_member VALUES (?,?,?)",
                                ((group_id, account, position) for account in members - previous))
            self.db.commit()
        except BaseException:
            self.db.rollback()
            raise

    def publish(self, group_id, author, publications):
        """Commit a bounded batch atomically, returning positions in input order."""
        if not 1 <= len(publications) <= 64 or any(
            not 1 <= len(item.event_id) <= 64 or not 1 <= len(item.ciphertext) <= 65536
            for item in publications
        ):
            raise ValueError("invalid publication")
        self.db.execute("BEGIN IMMEDIATE")
        try:
            epoch, last_position, _ = self._membership(group_id, author)
            positions = []
            for item in publications:
                existing = self.db.execute(
                    "SELECT position,epoch,ciphertext FROM journal_entry "
                    "WHERE group_id=? AND author=? AND event_id=?", (group_id, author, item.event_id)
                ).fetchone()
                if existing is not None:
                    if existing[1:] != (item.epoch, item.ciphertext):
                        raise ValueError("conflicting event ID")
                    positions.append(existing[0])
                    continue
                if item.epoch != epoch:
                    raise ValueError("outdated publication epoch")
                last_position += 1
                self.db.execute("INSERT INTO journal_entry VALUES (?,?,?,?,?,?)",
                                (group_id, last_position, author, item.event_id, epoch, item.ciphertext))
                positions.append(last_position)
            self.db.execute("UPDATE journal_group SET last_position=? WHERE id=?", (last_position, group_id))
            self.db.commit()
            return positions
        except BaseException:
            self.db.rollback()
            raise

    def read(self, group_id, reader, after, limit=64):
        """Return one page past the cursor, restricted to the membership window."""
        if after < 0 or not 1 <= limit <= 64:
            raise ValueError("invalid cursor or page size")
        self.db.execute("BEGIN")
        try:
            _, last_position, membership_start = self._membership(group_id, reader)
            if after > last_position:
                raise ValueError("cursor after end of journal")
            rows = self.db.execute(
                "SELECT position,author,event_id,epoch,ciphertext FROM journal_entry "
                "WHERE group_id=? AND position>? ORDER BY position LIMIT ?",
                (group_id, max(after, membership_start), limit)
            ).fetchall()
            self.db.commit()
            return [Entry(position, author, Publication(event, epoch, data))
                    for position, author, event, epoch, data in rows]
        except BaseException:
            self.db.rollback()
            raise

    def _membership(self, group_id, account):
        row = self.db.execute(
            "SELECT g.epoch,g.last_position,m.after_position FROM journal_group g "
            "JOIN journal_member m ON m.group_id=g.id WHERE g.id=? AND m.account=?",
            (group_id, account)
        ).fetchone()
        if row is None:
            raise PermissionError("group access denied")
        return row
