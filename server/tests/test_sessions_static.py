"""Source invariants for environments where compiling Rust is intentionally disabled.

These checks supplement (not replace) the async behavioral tests in storage.rs.
Run: python3 -m unittest discover -s server/tests -p 'test_sessions_static.py'
"""
from pathlib import Path
import re
import unittest

SERVER = Path(__file__).resolve().parents[1]
API = (SERVER / "src/api.rs").read_text()
STORAGE = (SERVER / "src/storage.rs").read_text()
RPC = (SERVER / "src/rpc.rs").read_text()
LISTING = STORAGE.split("pub async fn paged_sessions(", 1)[1].split("// History has its own", 1)[0]
NAMES = STORAGE.split("async fn session_name_budget(", 1)[1].split("fn filename_id(", 1)[0]


class SessionSourceInvariants(unittest.TestCase):
    def test_project_isolation_at_api_and_storage_boundaries(self):
        self.assertIn("a.project == project && !a.exited.load(Ordering::SeqCst)", API)
        self.assertIn("a.project == project && uuid::Uuid::parse_str(&a.id).is_ok()", LISTING)
        self.assertIn("config.project(project).is_none()", LISTING)

    def test_synthetic_row_uses_stable_time_and_no_path(self):
        self.assertIn("updated: a.opened_at.clone()", API)
        self.assertIn("pub opened_at: String", RPC)
        self.assertIn("path: PathBuf::new()", LISTING)
        self.assertIn('name: "New session".into()', LISTING)
        self.assertIn("NotFound => None", LISTING)

    def test_disk_duplicate_detection_precedes_cursor_filter(self):
        self.assertLess(LISTING.index("active_on_disk |="), LISTING.index("key >= *b"))
        self.assertIn("active.filter(|_| !active_on_disk)", LISTING)
        self.assertIn("key < *b", LISTING)
        self.assertIn("rows.truncate(MAX_LIST_CANDIDATES + 1)", LISTING)
        self.assertLess(LISTING.index("session.name.to_lowercase().contains(&query)"), LISTING.index("if items.len() == limit"))

    def test_names_have_io_frame_and_character_caps(self):
        self.assertRegex(STORAGE, r"const MAX_SESSION_NAME: usize = 120;")
        self.assertRegex(STORAGE, r"const MAX_SESSION_NAME_SCAN: usize = 64 \* 1024 \* 1024;")
        self.assertIn("budget.min(MAX_SESSION_NAME_SCAN as u64)", NAMES)
        self.assertIn("file.take(cap)", NAMES)
        self.assertIn("frame(&mut reader, MAX_FRAME)", NAMES)
        self.assertIn('raw.ends_with(b"\\n")', NAMES)
        self.assertRegex(NAMES, r"metadata_name\s*\.or\(first_user\)")
        self.assertIn("ch.is_whitespace() || ch.is_control()", STORAGE)
        self.assertIn("name.get(name.len() - 36..)?", STORAGE)

    def test_listing_and_name_readers_do_not_mutate_files_or_permissions(self):
        for source in [LISTING, NAMES]:
            for mutation in ["set_permissions", "private_dir", "create_dir", "OpenOptions", "write_all", "remove_file"]:
                self.assertNotIn(mutation, source)

    def test_search_budgets_cursors_and_partial_results_are_explicit(self):
        self.assertIn("MAX_LIST_CANDIDATES: usize = 64", STORAGE)
        self.assertIn("MAX_DIRECTORY_ENTRIES: usize = 4096", STORAGE)
        self.assertIn("MAX_LIST_IO: u64 = 512 * 1024 * 1024", STORAGE)
        self.assertIn("remaining -= read.bytes", LISTING)
        self.assertIn("last_scanned = Some(key)", LISTING)
        self.assertIn('"namePartial":name_partial', LISTING)
        self.assertIn('"partialReasons":partial_reasons', LISTING)
        self.assertIn("decoded.project == project", STORAGE)
        self.assertIn("decoded.query == query_hash(query)", STORAGE)
        self.assertIn("cursor.len() > 1024", STORAGE)
        self.assertIn("if cursor.len() > 512", STORAGE)  # shared/history codec unchanged
        self.assertIn("StatusCode::UNPROCESSABLE_ENTITY", API)
        self.assertIn('"session_index_limit"', API)

    def test_partial_pi_write_failure_is_explicitly_uncertain(self):
        self.assertIn('"uncertain":true', RPC)
        self.assertIn("acceptance is uncertain", RPC)

    def test_behavioral_regressions_are_present_for_rust_ci(self):
        for name in [
            "active_without_file_is_listed_only_in_its_project",
            "persisted_active_is_not_duplicated_or_marked_in_another_project",
            "synthetic_active_obeys_cursor_and_page_limit",
            "names_prefer_metadata_then_user_text_and_are_bounded",
            "name_scan_drains_oversized_lines_and_stops_at_budget",
        ]:
            self.assertIn("async fn " + name + "()", STORAGE)


if __name__ == "__main__":
    unittest.main()
