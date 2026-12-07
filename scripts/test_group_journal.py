import tempfile
import unittest
from pathlib import Path

from group_journal import GroupJournal, Publication


class GroupJournalTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.path = Path(self.directory.name) / "journal.db"
        self.journal = GroupJournal(self.path)
        self.addCleanup(self.journal.close)

    def test_batch_is_durable_idempotent_and_atomic(self):
        self.journal.set_members("group", 1, {"alice", "bob"})
        first = Publication("first", 1, b"opaque 1")
        second = Publication("second", 1, b"opaque 2")
        self.assertEqual(self.journal.publish("group", "alice", [first, second]), [1, 2])
        self.assertEqual(self.journal.publish("group", "alice", [second]), [2])
        third = Publication("third", 1, b"opaque 3")
        with self.assertRaisesRegex(ValueError, "conflicting"):
            self.journal.publish("group", "alice", [third, Publication("first", 1, b"different")])
        self.assertEqual(self.journal.publish("group", "alice", [third]), [3])
        reopened = GroupJournal(self.path)
        try:
            page = reopened.read("group", "bob", after=1)
            self.assertEqual([entry.position for entry in page], [2, 3])
            self.assertEqual([entry.publication for entry in page], [second, third])
        finally:
            reopened.close()

    def test_membership_revocation_and_epoch(self):
        self.journal.set_members("group", 1, {"alice", "bob"})
        self.journal.publish("group", "alice", [Publication("first", 1, b"opaque 1")])
        self.journal.set_members("group", 2, {"alice", "carol"})
        with self.assertRaises(PermissionError):
            self.journal.read("group", "bob", after=0)
        with self.assertRaises(PermissionError):
            self.journal.publish("group", "bob", [Publication("stale", 2, b"opaque")])
        with self.assertRaisesRegex(ValueError, "outdated"):
            self.journal.publish("group", "alice", [Publication("stale", 1, b"opaque")])
        self.journal.publish("group", "alice", [Publication("new", 2, b"opaque 2")])
        self.assertEqual([entry.position for entry in self.journal.read("group", "carol", after=0)], [2])
        self.assertEqual([entry.position for entry in self.journal.read("group", "alice", after=0)], [1, 2])

    def test_one_copy_for_a_thousand_members(self):
        members = {f"member-{number}" for number in range(1000)}
        self.journal.set_members("group", 1, members)
        for start in range(0, 100, 25):
            self.journal.publish("group", "member-0", [
                Publication(f"event-{i}", 1, b"opaque") for i in range(start, start + 25)
            ])
        for member in members:
            page = self.journal.read("group", member, after=95)
            self.assertEqual([entry.position for entry in page], [96, 97, 98, 99, 100])
        self.assertEqual(self.journal.db.execute("SELECT COUNT(*) FROM journal_entry").fetchone()[0], 100)


if __name__ == "__main__":
    unittest.main()
