#!/usr/bin/env python3
"""
Verification Harness: XianMusic Android Music Player (configurable for XianMusic repackage)
Testing R2 Zero Single-Line Comment Compliance, Code Integrity, Bracket Balance,
Git Diff Cleanliness, and Static Wiring Checks.
"""

import os
import re
import subprocess
import sys
from pygments.lexers.jvm import KotlinLexer
from pygments.token import Token

ROOT_DIR = os.path.dirname(os.path.abspath(__file__))

APP_NAME = "XianMusic"
APP_PACKAGE_PATH = "com/hirorizuki/xianmusic"
GITHUB_REPO_SLUG = "hirorizuki/xianmusic"
RUST_CORE_DIR = "kuro-core"
JAVA_ROOT = f"app/src/main/java/{APP_PACKAGE_PATH}"
SKIP_DIRS = {".git", ".agents", "build", "target", ".gradle"}


class Colors:
    GREEN = "\033[92m"
    RED = "\033[91m"
    YELLOW = "\033[93m"
    BLUE = "\033[94m"
    BOLD = "\033[1m"
    RESET = "\033[0m"


class TestSuite:
    def __init__(self):
        self.total = 0
        self.passed = 0
        self.failed = 0
        self.errors = []

    def assert_true(self, condition, test_id, description, details=""):
        self.total += 1
        if condition:
            self.passed += 1
            print(f"  [{Colors.GREEN}PASS{Colors.RESET}] {Colors.BOLD}{test_id}{Colors.RESET}: {description}")
        else:
            self.failed += 1
            msg = f"[{Colors.RED}FAIL{Colors.RESET}] {Colors.BOLD}{test_id}{Colors.RESET}: {description}"
            if details:
                msg += f"\n         Details: {details}"
            print(f"  {msg}")
            self.errors.append((test_id, description, details))

    def read_file(self, rel_path):
        full_path = os.path.join(ROOT_DIR, rel_path)
        if not os.path.isfile(full_path):
            return ""
        with open(full_path, "r", encoding="utf-8", errors="ignore") as f:
            return f.read()

    def file_exists(self, rel_path):
        return os.path.exists(os.path.join(ROOT_DIR, rel_path))


def walk_source_files(base_dir, extensions):
    if not os.path.isdir(base_dir):
        return
    for root, dirs, files in os.walk(base_dir):
        dirs[:] = sorted(d for d in dirs if d not in SKIP_DIRS)
        for fname in sorted(files):
            if fname.endswith(extensions):
                yield os.path.join(root, fname)


def find_rust_line_comments(code):
    """Returns list of (line_no, snippet) for // and /// comments outside Rust strings and block comments."""
    comments = []
    n = len(code)
    i = 0
    line_no = 1
    block_depth = 0
    while i < n:
        ch = code[i]
        nxt = code[i + 1] if i + 1 < n else ""
        if ch == "\n":
            line_no += 1
            i += 1
            continue
        if block_depth > 0:
            if ch == "/" and nxt == "*":
                block_depth += 1
                i += 2
            elif ch == "*" and nxt == "/":
                block_depth -= 1
                i += 2
            else:
                i += 1
            continue
        if ch == "/" and nxt == "*":
            block_depth = 1
            i += 2
            continue
        if ch == "/" and nxt == "/":
            end = code.find("\n", i)
            snippet = code[i:] if end == -1 else code[i:end]
            comments.append((line_no, snippet.strip()))
            i = n if end == -1 else end
            continue
        if (ch == "r" or (ch == "b" and nxt == "r")) and i + 1 < n:
            j = i + (2 if ch == "b" else 1)
            hashes = 0
            while j < n and code[j] == "#":
                hashes += 1
                j += 1
            if j < n and code[j] == '"':
                closing = '"' + ("#" * hashes)
                k = j + 1
                while k < n:
                    if code.startswith(closing, k):
                        i = k + len(closing)
                        break
                    if code[k] == "\n":
                        line_no += 1
                    k += 1
                else:
                    i = n
                continue
        if ch == '"' or (ch == "b" and nxt == '"'):
            i += 2 if ch == "b" else 1
            while i < n:
                c = code[i]
                if c == "\\":
                    if i + 1 < n and code[i + 1] == "\n":
                        line_no += 1
                    i += 2
                    continue
                if c == "\n":
                    line_no += 1
                if c == '"':
                    i += 1
                    break
                i += 1
            continue
        if ch == "'":
            if i + 1 < n and code[i + 1] == "\\":
                i += 2
                while i < n and code[i] != "'" and code[i] != "\n":
                    i += 1
                if i < n and code[i] == "'":
                    i += 1
                continue
            if i + 2 < n and code[i + 2] == "'":
                i += 3
                continue
        i += 1
    return comments


def extract_kotlin_function_body(source, signature_pattern, lexer):
    match = re.search(signature_pattern, source)
    if not match:
        return ""
    open_brace = source.find("{", match.end() - 1)
    if open_brace == -1:
        return ""
    tokens = list(lexer.get_tokens(source[open_brace:]))
    depth = 0
    collected = []
    started = False
    for ttype, val in tokens:
        if ttype not in Token.Literal.String and ttype not in Token.Comment:
            for ch in val:
                if ch == "{":
                    depth += 1
                    started = True
                elif ch == "}":
                    depth -= 1
        if started:
            collected.append(val)
            if depth == 0:
                break
    return "".join(collected)


suite = TestSuite()
kotlin_lexer = KotlinLexer()

print(f"\n{Colors.BLUE}{Colors.BOLD}======================================================================{Colors.RESET}")
print(f"{Colors.BLUE}{Colors.BOLD}   {APP_NAME.upper()} ANDROID MUSIC PLAYER — VERIFICATION SUITE                  {Colors.RESET}")
print(f"{Colors.BLUE}{Colors.BOLD}======================================================================{Colors.RESET}\n")

print(f"{Colors.BOLD}>>> 1. Codebase Hygiene, Syntax Integrity & R2 Comment Constraint{Colors.RESET}")

single_comments_found = []
multiline_comment_files = 0
multiline_comment_total = 0
for p in walk_source_files(ROOT_DIR, (".kt", ".kts")):
    with open(p, "r", encoding="utf-8", errors="ignore") as fp:
        code = fp.read()
    tokens = list(kotlin_lexer.get_tokens(code))
    cmts = [v for t, v in tokens if t in Token.Comment.Single]
    if cmts:
        single_comments_found.append((os.path.relpath(p, ROOT_DIR), len(cmts), cmts[:2]))
    multi = [v for t, v in tokens if t in Token.Comment.Multiline]
    if multi:
        multiline_comment_files += 1
        multiline_comment_total += len(multi)

suite.assert_true(
    len(single_comments_found) == 0,
    "R2-01",
    "Zero single-line // comments in all Kotlin and Gradle files",
    f"Found in {len(single_comments_found)} files: {single_comments_found[:3]}"
)
if multiline_comment_total > 0:
    print(f"  [{Colors.YELLOW}INFO{Colors.RESET}] R2-01 note: {multiline_comment_total} block/KDoc comments across {multiline_comment_files} Kotlin/Gradle files (not failed by R2-01).")

rust_dir = os.path.join(ROOT_DIR, RUST_CORE_DIR)
rust_dir_exists = os.path.isdir(rust_dir)
rust_comments_found = []
if rust_dir_exists:
    for p in walk_source_files(rust_dir, (".rs",)):
        with open(p, "r", encoding="utf-8", errors="ignore") as fp:
            code = fp.read()
        cmts = find_rust_line_comments(code)
        if cmts:
            rust_comments_found.append((os.path.relpath(p, ROOT_DIR), cmts[:2]))

suite.assert_true(
    rust_dir_exists and len(rust_comments_found) == 0,
    "R2-02",
    f"Zero // and /// comments in Rust {RUST_CORE_DIR} source files (excluding target/)",
    f"dir_exists={rust_dir_exists}, found={rust_comments_found[:3]}"
)

non_string_slashes = []
for p in walk_source_files(ROOT_DIR, (".kt", ".kts")):
    rel = os.path.relpath(p, ROOT_DIR)
    with open(p, "r", encoding="utf-8", errors="ignore") as fp:
        code = fp.read()
    for ttype, val in kotlin_lexer.get_tokens(code):
        if "//" in val and ttype not in Token.Comment.Multiline and ttype not in Token.Literal.String:
            non_string_slashes.append((rel, str(ttype), val.strip()[:60]))
if rust_dir_exists:
    for p in walk_source_files(rust_dir, (".rs",)):
        rel = os.path.relpath(p, ROOT_DIR)
        with open(p, "r", encoding="utf-8", errors="ignore") as fp:
            code = fp.read()
        for line_no, snippet in find_rust_line_comments(code):
            non_string_slashes.append((rel, f"line:{line_no}", snippet[:60]))

suite.assert_true(
    len(non_string_slashes) == 0,
    "R2-03",
    "All non-block-comment // occurrences in Kotlin/Gradle/Rust are inside string literals",
    f"Unexpected // found: {non_string_slashes[:3]}"
)

unbalanced_files = []
pairs = {")": "(", "]": "[", "}": "{"}
for p in walk_source_files(ROOT_DIR, (".kt", ".kts")):
    with open(p, "r", encoding="utf-8", errors="ignore") as fp:
        code = fp.read()
    tokens = list(kotlin_lexer.get_tokens(code))
    stack = []
    mismatch = None
    for ttype, val in tokens:
        if ttype not in Token.Literal.String and ttype not in Token.Comment:
            for ch in val:
                if ch in "([{":
                    stack.append(ch)
                elif ch in ")]}":
                    if not stack or stack[-1] != pairs[ch]:
                        mismatch = f"Mismatched {ch}"
                        break
                    stack.pop()
            if mismatch:
                break
    if stack or mismatch:
        unbalanced_files.append((os.path.relpath(p, ROOT_DIR), mismatch or f"Unclosed {stack}"))

suite.assert_true(
    len(unbalanced_files) == 0,
    "SYN-01",
    "Balanced brackets and delimiters across all Kotlin and Gradle files",
    f"Unbalanced files: {unbalanced_files}"
)

expected_literals = [
    ("settings.gradle.kts", "https://jitpack.io"),
    (f"{JAVA_ROOT}/data/model/Track.kt", 'if (u.startsWith("//"))'),
    (f"{JAVA_ROOT}/data/remote/MusicRepository.kt", 'if (u.startsWith("//"))'),
    (f"{JAVA_ROOT}/data/remote/MusicRepository.kt", "https://music.youtube.com"),
    (f"{JAVA_ROOT}/data/update/UpdateManager.kt", f"https://api.github.com/repos/{GITHUB_REPO_SLUG}/releases/latest"),
    (f"{RUST_CORE_DIR}/src/innertube.rs", 'if u.starts_with("//")'),
    (f"{RUST_CORE_DIR}/src/translator.rs", "https://oneshot.fal.free.deepl.com/v1/translate"),
]
missing_literals = []
for f_rel, pattern in expected_literals:
    if not suite.file_exists(f_rel):
        missing_literals.append((f_rel, "FILE_MISSING"))
    elif pattern not in suite.read_file(f_rel):
        missing_literals.append((f_rel, pattern))

suite.assert_true(
    len(missing_literals) == 0,
    "IMM-01",
    "Key string literals and API URLs preserved without corruption",
    f"Missing patterns: {missing_literals}"
)

git_unstaged = subprocess.run(["git", "diff", "--check"], cwd=ROOT_DIR, capture_output=True, text=True)
git_staged = subprocess.run(["git", "diff", "--cached", "--check"], cwd=ROOT_DIR, capture_output=True, text=True)
git_ok = (
    git_unstaged.returncode == 0
    and git_unstaged.stdout == ""
    and git_staged.returncode == 0
    and git_staged.stdout == ""
)
git_details = " | ".join(
    part for part in [
        git_unstaged.stdout.strip(),
        git_unstaged.stderr.strip(),
        git_staged.stdout.strip(),
        git_staged.stderr.strip(),
    ] if part
)
suite.assert_true(
    git_ok,
    "GIT-01",
    "Clean git diff for unstaged and staged changes",
    git_details
)

print(f"\n{Colors.BOLD}>>> 2. Category 1: UI & Navigation Architecture{Colors.RESET}")

search_screen = suite.read_file(f"{JAVA_ROOT}/ui/screens/SearchScreen.kt")
main_activity = suite.read_file(f"{JAVA_ROOT}/MainActivity.kt")
nav_stage1 = ("BackHandler(enabled = searchQuery.isNotEmpty())" in search_screen or "BackHandler(enabled = !isPlayerExpanded && searchQuery.isNotEmpty())" in search_screen) and 'searchQuery = ""' in search_screen
nav_stage2 = ("BackHandler(enabled = isSearchActive && searchQuery.isEmpty())" in search_screen or "BackHandler(enabled = !isPlayerExpanded && isSearchActive && searchQuery.isEmpty())" in search_screen) and "isSearchActive = false" in search_screen
nav_main = "BackHandler(enabled = isExpanded)" in main_activity and "expandPlayer(false)" in main_activity
suite.assert_true(
    nav_stage1 and nav_stage2 and nav_main,
    "NAV-CORE-01",
    "Staged back navigation in SearchScreen and backstack preservation in MainActivity",
    f"stage1={nav_stage1}, stage2={nav_stage2}, main={nav_main}"
)

ui01_textfield = "focusedTextColor = colors.textPrimary" in search_screen and "unfocusedTextColor = colors.textPrimary" in search_screen
ui01_track_title = "if (isCurrent) colors.accent else colors.textPrimary" in search_screen
ui01_headers = ("Pencarian Terbaru" in search_screen or "Discover something new" in search_screen) and "colors.textPrimary" in search_screen
ui01_not_found = "colors.textMuted" in search_screen and "colors.textPrimary" in search_screen
suite.assert_true(
    ui01_textfield and ui01_track_title and ui01_headers and ui01_not_found,
    "UI-01",
    "Light Theme text contrast in SearchScreen",
    f"textfield={ui01_textfield}, track_title={ui01_track_title}, headers={ui01_headers}, not_found={ui01_not_found}"
)

library_screen = suite.read_file(f"{JAVA_ROOT}/ui/screens/LibraryScreen.kt")
ui02_check = ("BackHandler(enabled = selectedPlaylistId != null)" in library_screen or "BackHandler(enabled = !isPlayerExpanded && selectedPlaylistId != null)" in library_screen) and "selectedPlaylistId = null" in library_screen
suite.assert_true(
    ui02_check,
    "UI-02",
    "LibraryScreen BackHandler resets playlist detail view",
    "BackHandler for selectedPlaylistId not found"
)

home_screen = suite.read_file(f"{JAVA_ROOT}/ui/screens/HomeScreen.kt")
home_cards = suite.read_file(f"{JAVA_ROOT}/ui/screens/HomeCards.kt")
ui03_check = ('BackHandler(enabled = selectedGenre != "Semua")' in home_screen or 'BackHandler(enabled = !isPlayerExpanded && selectedGenre != "Semua")' in home_screen) and "selectedGenre = " in home_screen
suite.assert_true(
    ui03_check,
    "UI-03",
    "HomeScreen BackHandler resets genre filter to 'Semua'",
    "BackHandler for selectedGenre not found"
)

full_player = suite.read_file(f"{JAVA_ROOT}/ui/components/FullPlayerSheet.kt")
ui04_check = "BackHandler(enabled = showFullScreenLyrics)" in full_player and "showFullScreenLyrics = false" in full_player and "BackHandler(enabled = isExpanded)" in main_activity
suite.assert_true(
    ui04_check,
    "UI-04",
    "BackHandler in FullPlayerSheet for lyrics sheet and MainActivity for full player",
    "Lyrics or FullPlayer BackHandler missing"
)

track_options = suite.read_file(f"{JAVA_ROOT}/ui/components/TrackOptionsBottomSheet.kt")
has_share = "Intent(Intent.ACTION_SEND)" in track_options and "player_share" in track_options
has_playlist = "onAddToPlaylist()" in track_options
has_queue = "viewModel.addToQueue(track)" in track_options and "onOpenQueue()" in track_options
has_fav = "viewModel.toggleFavorite(track)" in track_options
has_lyrics = "onOpenLyrics()" in track_options
suite.assert_true(
    has_share and has_playlist and has_queue and has_fav and has_lyrics,
    "UI-05",
    "TrackOptionsBottomSheet buttons wired to functional actions",
    f"share={has_share}, playlist={has_playlist}, queue={has_queue}, fav={has_fav}, lyrics={has_lyrics}"
)

profile_sheet = suite.read_file(f"{JAVA_ROOT}/ui/components/ProfileMenuSheet.kt")
has_logout = "onLogoutClick()" in profile_sheet
has_login = "onLoginClick()" in profile_sheet
has_stats = "showStatsDialog = true" in profile_sheet
suite.assert_true(
    has_logout and has_login and has_stats,
    "UI-06",
    "ProfileMenuSheet buttons wired to functional actions",
    f"logout={has_logout}, login={has_login}, stats={has_stats}"
)

saveable_in_library = "selectedTab by rememberSaveable" in library_screen and "selectedPlaylistId by rememberSaveable" in library_screen
saveable_in_home = "selectedGenre by rememberSaveable" in home_screen
saveable_in_player = "showFullScreenLyrics by rememberSaveable" in full_player
suite.assert_true(
    saveable_in_library and saveable_in_home and saveable_in_player,
    "UI-07",
    "Configuration change state preserved via rememberSaveable",
    f"library={saveable_in_library}, home={saveable_in_home}, player={saveable_in_player}"
)

fullscreen_lyrics = suite.read_file(f"{JAVA_ROOT}/ui/components/FullScreenLyricsSheet.kt")
insets_in_lyrics = "statusBarsPadding()" in fullscreen_lyrics or "WindowInsets.statusBars" in fullscreen_lyrics
insets_in_player = "statusBarsPadding()" in full_player or "navigationBarsPadding()" in full_player or "WindowInsets.navigationBars" in full_player
suite.assert_true(
    insets_in_lyrics and insets_in_player,
    "UI-08",
    "Window insets applied to player and lyrics sheets",
    f"lyrics_insets={insets_in_lyrics}, player_insets={insets_in_player}"
)

ui09_check = (
    ("!listState.isScrollInProgress" in fullscreen_lyrics
     or "snapshotFlow { listState.isScrollInProgress }" in fullscreen_lyrics)
    and "animateScrollToItem" in fullscreen_lyrics
)
suite.assert_true(
    ui09_check,
    "UI-09",
    "FullScreenLyricsSheet pauses auto-scroll during active user scroll gesture",
    "isScrollInProgress guard not found"
)

widgets = suite.read_file(f"{JAVA_ROOT}/widget/KuroWidgets.kt")
service = suite.read_file(f"{JAVA_ROOT}/service/PlaybackService.kt")
main_has_extra = "EXTRA_EXPAND_PLAYER" in main_activity and "onNewIntent" in main_activity and "expandPlayer(true)" in main_activity
widget_has_extra = "EXTRA_EXPAND_PLAYER" in widgets
service_has_extra = "EXTRA_EXPAND_PLAYER" in service
suite.assert_true(
    main_has_extra and widget_has_extra and service_has_extra,
    "UI-10",
    "Notification & widget tap delivers EXTRA_EXPAND_PLAYER handled in MainActivity onNewIntent",
    f"main={main_has_extra}, widget={widget_has_extra}, service={service_has_extra}"
)

orphaned_path = f"{JAVA_ROOT}/ui/components/SyncedLyricsView.kt"
ui11_check = not suite.file_exists(orphaned_path)
suite.assert_true(
    ui11_check,
    "UI-11",
    "Dead orphaned component SyncedLyricsView.kt cleanly removed",
    f"File {orphaned_path} still exists" if not ui11_check else ""
)

dynamic_theme = suite.read_file(f"{JAVA_ROOT}/ui/theme/DynamicThemeHelper.kt")
ui12_cache = "getCachedColor" in dynamic_theme and "colorCache" in dynamic_theme
ui12_anim = "animateColorAsState" in dynamic_theme and "tween(durationMillis = 450" in dynamic_theme
suite.assert_true(
    ui12_cache and ui12_anim,
    "UI-12",
    "DynamicThemeHelper uses LRU cache and 450ms crossfade",
    f"cache={ui12_cache}, anim={ui12_anim}"
)

print(f"\n{Colors.BOLD}>>> 3. Category 2: Playback Pipeline & Media Lifecycle{Colors.RESET}")

player_queue = suite.read_file(f"{JAVA_ROOT}/data/player/PlayerQueueManager.kt")
music_vm = suite.read_file(f"{JAVA_ROOT}/viewmodel/MusicViewModel.kt")
music_repo = suite.read_file(f"{JAVA_ROOT}/data/remote/MusicRepository.kt")

service_decoupled = "PlayerQueueManager" in service and "getNextTrack" in service and "getPreviousTrack" in service
suite.assert_true(
    service_decoupled,
    "PB-01",
    "PlaybackService directly orchestrates playback via PlayerQueueManager",
    "PlaybackService does not bind directly to PlayerQueueManager"
)

pb02_check = "STATE_ENDED" in service and "getNextTrack(userInitiated = false" in service and "playTrack" in service
suite.assert_true(
    pb02_check,
    "PB-02",
    "PlaybackService advances queue automatically upon STATE_ENDED",
    "STATE_ENDED auto-advance handling missing from PlaybackService"
)

pb03_queue = "consecutiveErrors" in player_queue and "recordPlaybackFailure" in player_queue
suite.assert_true(
    pb03_queue,
    "PB-03",
    "PlayerQueueManager caps consecutive skipping cascade",
    "consecutiveErrors tracking missing in PlayerQueueManager"
)

pb04_ttl = "CACHE_EXPIRY_MS = 20 * 60 * 1000L" in music_repo
pb04_evict = "fun evictStreamUrl(" in music_repo and "streamUrlCache.remove" in music_repo
suite.assert_true(
    pb04_ttl and pb04_evict,
    "PB-04",
    "Stream URL cache TTL 20m with evictStreamUrl on error",
    f"ttl={pb04_ttl}, evict={pb04_evict}"
)

pb05_check = "playTrack(track: Track, newQueue: List<Track>" in player_queue and "queue.add(track)" in player_queue and "indexOfFirst" in player_queue
suite.assert_true(
    pb05_check,
    "PB-05",
    "playTrack inserts unqueued tracks without desynchronization",
    "Queue insertion branch missing in playTrack"
)

pb06_deck = "generateFisherYatesDeck" in player_queue and "shuffleDeck" in player_queue
pb06_history = "playbackHistory" in player_queue and "removeLast" in player_queue
suite.assert_true(
    pb06_deck and pb06_history,
    "PB-06",
    "Shuffle uses Fisher-Yates deck with playbackHistory stack",
    f"deck={pb06_deck}, history={pb06_history}"
)

pb07_check = "onValueChangeFinished" in full_player and "isDragging" in full_player and "viewModel.seekTo" in full_player
suite.assert_true(
    pb07_check,
    "PB-07",
    "FullPlayerSheet scrubber seeks on drag completion",
    "onValueChangeFinished seek buffer missing in FullPlayerSheet"
)

seek_body = extract_kotlin_function_body(music_vm, r"fun seekTo\(positionMs: Long\)\s*\{", kotlin_lexer)
pb08_safe = bool(seek_body) and "play()" not in seek_body and "playWhenReady = true" not in seek_body and "seekTo" in seek_body
suite.assert_true(
    pb08_safe,
    "PB-08",
    "Seeking while paused preserves paused state (brace-matched body check)",
    f"seek_body_len={len(seek_body)}, snippet={seek_body[:120].strip()}"
)

pb09_queue = "userInitiated" in player_queue and "REPEAT_MODE_ONE" in player_queue and "!userInitiated" in player_queue
pb09_vm = "userInitiated: Boolean = true" in music_vm
suite.assert_true(
    pb09_queue and pb09_vm,
    "PB-09",
    "User skip in repeat-one traverses to next song",
    f"queue={pb09_queue}, vm={pb09_vm}"
)

pb10_check = "DISCONTINUITY_REASON_SEEK" in music_vm and "onPositionDiscontinuity" in music_vm
suite.assert_true(
    pb10_check,
    "PB-10",
    "Player listener catches DISCONTINUITY_REASON_SEEK",
    "DISCONTINUITY_REASON_SEEK handler missing in MusicViewModel"
)

pb11_timeout = "updatePauseTimeout" in service and "PAUSE_TIMEOUT_MS" in service and "5 * 60 * 1000L" in service
pb11_demote = "stopForeground(STOP_FOREGROUND_DETACH)" in service and "pauseTimeoutJob" in service
suite.assert_true(
    pb11_timeout and pb11_demote,
    "PB-11",
    "PlaybackService implements 5m pause timeout detaching foreground",
    f"timeout={pb11_timeout}, demote={pb11_demote}"
)

pb12_check = "playTrackAtIndex" in player_queue and "playTrackAtIndex" in music_vm
suite.assert_true(
    pb12_check,
    "PB-12",
    "Queue navigation targets positional index via playTrackAtIndex",
    "playTrackAtIndex missing in PlayerQueueManager or MusicViewModel"
)

queue_sheet = suite.read_file(f"{JAVA_ROOT}/ui/components/QueueBottomSheet.kt")
pb13_remove = "removeFromQueue" in player_queue and "removeFromQueue" in music_vm
pb13_move = "moveQueueItem" in player_queue and "moveQueueItem" in music_vm
pb13_clear = "clearUpcomingQueue" in player_queue and "clearUpcomingQueue" in music_vm
pb13_ui = "removeFromQueue" in queue_sheet or "clearUpcomingQueue" in queue_sheet
suite.assert_true(
    pb13_remove and pb13_move and pb13_clear and pb13_ui,
    "PB-13",
    "Queue management operations implemented: remove, move, clear upcoming",
    f"remove={pb13_remove}, move={pb13_move}, clear={pb13_clear}, ui={pb13_ui}"
)

pb14_check = "COMMAND_SEEK_TO_NEXT" in service and "hasNext()" in service and "COMMAND_SEEK_TO_PREVIOUS" in service and "hasPrevious()" in service
suite.assert_true(
    pb14_check,
    "PB-14",
    "MediaSession commands bound to queue bounds",
    "Available commands reporting not bound to queue bounds"
)

pb15_check = "anchorPosition" in music_vm and "anchorTimestamp" in music_vm and ("lastGroundTruthSync" in music_vm or "calcPos" in music_vm)
suite.assert_true(
    pb15_check,
    "PB-15",
    "Progress tracker anchors elapsed real-time with backward seek snap",
    "Anchor position / elapsed tracking missing in MusicViewModel"
)

lyrics_model = suite.read_file(f"{JAVA_ROOT}/data/lyrics/LyricsModel.kt")
pb16_check = "fun isIntroToken(" in lyrics_model and "getCurrentLineIndex" in lyrics_model
suite.assert_true(
    pb16_check,
    "PB-16",
    "LyricsModel implements isIntroToken",
    "isIntroToken function missing in LyricsModel"
)

pb17_field = "endTimeMs: Long? = null" in lyrics_model
pb17_active = "endTimeMs" in lyrics_model and "effectivePos > end" in lyrics_model
suite.assert_true(
    pb17_field and pb17_active,
    "PB-17",
    "LyricLine models endTimeMs for instrumental solos",
    f"field={pb17_field}, active={pb17_active}"
)

lrc_parser = suite.read_file(f"{JAVA_ROOT}/data/lyrics/LrcParser.kt")
pb18_tag = "OFFSET_TAG_REGEX" in lrc_parser or "offset" in lrc_parser.lower()
pb18_apply = "offsetMs" in lrc_parser and "timeMs =" in lrc_parser
suite.assert_true(
    pb18_tag and pb18_apply,
    "PB-18",
    "LrcParser parses [offset:+/-ms] header tags",
    f"tag={pb18_tag}, apply={pb18_apply}"
)

lyrics_repo = suite.read_file(f"{JAVA_ROOT}/data/lyrics/LyricsRepository.kt")
pb19_check = "[[[" in lyrics_repo and "]]]" in lyrics_repo and "tagRegex" in lyrics_repo
suite.assert_true(
    pb19_check,
    "PB-19",
    "Lyrics translation batching uses indexed delimiter tokens",
    "Indexed delimiter tokens not found in LyricsRepository"
)

print(f"\n{Colors.BOLD}>>> 4. Category 3: State Management & Data Layer{Colors.RESET}")

st01_queue = "isErrorRecovery: Boolean = false" in player_queue and "!isErrorRecovery" in player_queue
st01_vm = "isErrorRecovery: Boolean = false" in music_vm and "getNextTrack" in music_vm
st01_service = "isErrorRecovery" in service
suite.assert_true(
    st01_queue and st01_vm and st01_service,
    "ST-01",
    "Playback error handler passes isErrorRecovery breaking repeat-one retry loop",
    f"queue={st01_queue}, vm={st01_vm}, service={st01_service}"
)

st02_result = "LyricsFetchResult" in lyrics_repo
st02_guard = "!hadNetworkError" in lyrics_repo and "emptyMarker" in lyrics_repo
suite.assert_true(
    st02_result and st02_guard,
    "ST-02",
    "Negative lyrics cache committed only on confirmed empty responses",
    f"result={st02_result}, guard={st02_guard}"
)

settings_mgr = suite.read_file(f"{JAVA_ROOT}/data/settings/SettingsManager.kt")
st03_size = 'File(context.cacheDir, "lyrics_cache_v8")' in settings_mgr
st03_count = settings_mgr.count('"lyrics_cache_v8"')
suite.assert_true(
    st03_size and st03_count >= 3,
    "ST-03",
    "SettingsManager includes lyrics_cache_v8 in size and clear routines",
    f"size={st03_size}, count={st03_count}"
)

st04_vm = "_genreTracks" in music_vm and "loadGenreTracks" in music_vm
st04_home = "viewModel.genreTracks" in home_screen and "loadGenreTracks" in home_screen
suite.assert_true(
    st04_vm and st04_home,
    "ST-04",
    "Dedicated _genreTracks StateFlow isolates HomeScreen discovery",
    f"vm={st04_vm}, home={st04_home}"
)

st05_check = "_isLoadingLyrics.value = false" in music_vm and "finally" in music_vm
suite.assert_true(
    st05_check,
    "ST-05",
    "Lyrics resync coroutine resets _isLoadingLyrics in finally block",
    "finally block resetting _isLoadingLyrics not found in MusicViewModel"
)

login_dialog = suite.read_file(f"{JAVA_ROOT}/ui/components/LoginWebViewDialog.kt")
st06_check = "cookieManager.removeAllCookies(null)" in login_dialog and "cookieManager.flush()" in login_dialog
suite.assert_true(
    st06_check,
    "ST-06",
    "LoginWebViewDialog purges stale cookies prior to auth WebView",
    "removeAllCookies / flush not found in LoginWebViewDialog"
)

audio_output = suite.read_file(f"{JAVA_ROOT}/data/audio/AudioOutputManager.kt")
st07_check = "RECEIVER_NOT_EXPORTED" in audio_output and "registerReceiver" in audio_output
suite.assert_true(
    st07_check,
    "ST-07",
    "AudioOutputManager registers receiver with RECEIVER_NOT_EXPORTED",
    "RECEIVER_NOT_EXPORTED flag not found in AudioOutputManager"
)

history_store_path = f"{JAVA_ROOT}/data/cache/HistoryStore.kt"
taste_mgr_path = f"{JAVA_ROOT}/data/recommendation/TasteManager.kt"
if os.path.exists(os.path.join(ROOT_DIR, taste_mgr_path)):
    taste_mgr = suite.read_file(taste_mgr_path)
    st08_taste = "persistTasteDataAsync" in taste_mgr and "coroutineScope.launch" in taste_mgr
else:
    taste_mgr = suite.read_file(history_store_path)
    st08_taste = "saveListAsync" in taste_mgr and "scope.launch" in taste_mgr
st08_favs = "saveStoredFavorites" in music_vm and "Dispatchers.IO" in music_vm
suite.assert_true(
    st08_favs and st08_taste,
    "ST-08",
    "Disk serialization offloaded to Dispatchers.IO",
    f"favs={st08_favs}, taste={st08_taste}"
)

st09_lock = "private val lock = Any()" in player_queue and "synchronized(lock)" in player_queue
st09_methods = player_queue.count("synchronized(lock)") >= 6
suite.assert_true(
    st09_lock and st09_methods,
    "ST-09",
    "Compound queue operations synchronized via monitor lock",
    f"lock={st09_lock}, synchronized_count={player_queue.count('synchronized(lock)')}"
)

print(f"\n{Colors.BOLD}>>> 5. Algorithmic Self-Checks (Python Reference Only — NOT Kotlin/Rust Execution){Colors.RESET}")

def simulate_lrc_offset_parse(lrc_text):
    offset_match = re.search(r"\[offset:\s*([+-]?\d+)\s*\]", lrc_text, re.I)
    offset_ms = int(offset_match.group(1)) if offset_match else 0
    time_re = re.compile(r"\[\s*(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?\s*\]")
    lines = []
    for line in lrc_text.splitlines():
        trimmed = line.strip()
        m = time_re.search(trimmed)
        if m:
            mins = int(m.group(1))
            secs = int(m.group(2))
            ms_str = m.group(3) or "0"
            ms = int(ms_str) * (100 if len(ms_str) == 1 else 10 if len(ms_str) == 2 else 1)
            text = trimmed[m.end():].strip()
            lines.append((max(0, mins * 60000 + secs * 1000 + ms + offset_ms), text))
    return lines

sample_lrc = """[offset: +500]
[00:01.00]First line
[00:02.50]Second line"""
sim_res = simulate_lrc_offset_parse(sample_lrc)
suite.assert_true(
    sim_res == [(1500, "First line"), (3000, "Second line")],
    "SIM-01",
    "[ALGO SELF-CHECK] Reference LRC offset math (+500ms)",
    f"result={sim_res}"
)

def simulate_get_current_line(lines, pos_ms):
    if not lines or pos_ms < lines[0][0]:
        return -1
    first_time, first_text, _ = lines[0]
    is_intro = first_text.lower().strip() in ["♪", "instrumental", "(intro)", "intro", ""]
    if first_time == 0 and is_intro and len(lines) > 1 and pos_ms < lines[1][0]:
        return -1
    idx = -1
    for i, (t, _, _) in enumerate(lines):
        if t <= pos_ms:
            idx = i
        else:
            break
    if idx >= 0:
        _, _, end = lines[idx]
        if end is not None and pos_ms > end:
            return -1
    return idx

test_lyrics = [
    (0, "♪", 3000),
    (3000, "Hello World", 5000),
    (7000, "Guitar Solo Line", 8000)
]
suite.assert_true(
    simulate_get_current_line(test_lyrics, 1500) == -1
    and simulate_get_current_line(test_lyrics, 4000) == 1
    and simulate_get_current_line(test_lyrics, 6000) == -1,
    "SIM-02",
    "[ALGO SELF-CHECK] Reference intro suppression and endTimeMs solo gap",
    "Reference logic mismatch"
)

def simulate_fisher_yates(queue_size, current_index):
    deck = [i for i in range(queue_size) if i != current_index]
    import random
    random.seed(42)
    for i in range(len(deck) - 1, 0, -1):
        j = random.randint(0, i)
        deck[i], deck[j] = deck[j], deck[i]
    return deck

deck_res = simulate_fisher_yates(10, 3)
suite.assert_true(
    len(deck_res) == 9 and 3 not in deck_res and set(deck_res) == {0, 1, 2, 4, 5, 6, 7, 8, 9},
    "SIM-03",
    "[ALGO SELF-CHECK] Reference Fisher-Yates deck invariants",
    f"deck={deck_res}"
)

print(f"\n{Colors.BOLD}>>> 6. Static Wiring Remediations & Regression Guards{Colors.RESET}")

widget_compact_xml = suite.read_file("app/src/main/res/layout/widget_kuro_compact.xml")
widget_square_xml = suite.read_file("app/src/main/res/layout/widget_kuro_square.xml")
widget_bg_xml = suite.read_file("app/src/main/res/drawable/widget_background.xml")
ic_notif_xml = suite.read_file("app/src/main/res/drawable/ic_notification.xml")
auth_mgr = suite.read_file(f"{JAVA_ROOT}/data/auth/AuthManager.kt")
vibe_screen = suite.read_file(f"{JAVA_ROOT}/ui/screens/VibeScreen.kt")
liriqo_rs = suite.read_file(f"{RUST_CORE_DIR}/src/liriqo.rs")

wgt01_check = (
    'android:clipToOutline="true"' in widget_compact_xml
    and 'android:clipToOutline="true"' in widget_square_xml
    and "widgetSizeDp" in widgets
    and "usesLargeLayout" in widgets
    and "roundedBitmap" in widgets
    and "<stroke" not in widget_bg_xml
)
suite.assert_true(
    wgt01_check,
    "WGT-01",
    "Widget clipping & aspect sizing (widgetSizeDp, usesLargeLayout, roundedBitmap, single border)",
    "Missing widget clipping or aspect-sizing components"
)

wgt02_check = (
    "renderEpoch" in widgets
    and "presenceCacheEpoch" in widgets
    and "isTrackStillCurrent" in widgets
    and "controller.isConnected" in widgets
    and "currentAccountFingerprintState()" in widgets
    and "releaseControllerOnce()" in widgets
)
suite.assert_true(
    wgt02_check,
    "WGT-02",
    "Widget session isolation, renderEpoch guard, receiver lifecycle, and presence cache epoch",
    "Missing widget concurrency/session guard"
)

fade01_check = (
    "HorizontalPager" in main_activity
    and "pagerMotionBlurTransition" in main_activity
    and "CompositingStrategy.Offscreen" not in main_activity
    and "CompositingStrategy.Offscreen" not in home_screen
    and "CompositingStrategy.Offscreen" not in vibe_screen
)
suite.assert_true(
    fade01_check,
    "FADE-01",
    "HorizontalPager with pagerMotionBlurTransition and no Offscreen compositing overhead",
    "Missing HorizontalPager or unexpected Offscreen compositing"
)

ytm01_check = (
    "YTM_PARAMS_SONGS" in music_repo
    and "YTM_PARAMS_VIDEOS" in music_repo
    and "musicCardShelfRenderer" in music_repo
    and "extractVideoIdFromResponsiveItem" in music_repo
    and "extractArtistAndDuration" in music_repo
    and "searchTracks(query)" in music_vm
)
suite.assert_true(
    ytm01_check,
    "YTM-01",
    "YT Music search parity markers present",
    "Missing YT Music search parity components"
)

auth01_check = (
    "googleAccountHeaderRenderer" in auth_mgr
    and "accountItem" in auth_mgr
    and "tryFetchAccountsList" in auth_mgr
    and "tryScrapeWebProfile" in auth_mgr
    and "normalizeAvatarUrl" in auth_mgr
    and "applyAuthToRequest" in auth_mgr
    and "mergeCookieStrings" in login_dialog
)
suite.assert_true(
    auth01_check,
    "AUTH-01",
    "Multi-account Google profile discovery and cookie merge markers present",
    "Missing multi-account profile fallback components"
)

notif01_check = (
    "M29,56 C33,56" in ic_notif_xml
    and "badgeNotificationArtwork" in service
    and "setSmallIcon(R.drawable.ic_notification)" in service
)
suite.assert_true(
    notif01_check,
    "NOTIF-01",
    "Notification vector logo and artwork badge markers present",
    "Missing notification logo vector or artwork badge"
)

bug01_check = (
    "formatMixBadgeLabel" in home_cards
    and "track.artist.take(12)" not in home_cards
    and "getRadioTracks(track.id)" in service
)
suite.assert_true(
    bug01_check,
    "BUG-01",
    "Mix badge truncation and background radio replenish markers present",
    "Missing additional bug fixes"
)

mini_player = suite.read_file(f"{JAVA_ROOT}/ui/components/MiniPlayer.kt")
track_item = suite.read_file(f"{JAVA_ROOT}/ui/components/TrackItem.kt")
manifest_xml = suite.read_file("app/src/main/AndroidManifest.xml")

back01_check = (
    "BackHandler(enabled = !showFullScreenLyrics)" in full_player
    and "BackHandler(enabled = !isPlayerExpanded && searchQuery.isNotEmpty())" in search_screen
    and "BackHandler(enabled = !isPlayerExpanded && selectedPlaylistId != null)" in library_screen
    and 'BackHandler(enabled = !isPlayerExpanded && selectedGenre != "Semua")' in home_screen
    and "canNavigateBack" in login_dialog
    and 'enableOnBackInvokedCallback="true"' in manifest_xml
)
suite.assert_true(
    back01_check,
    "BACK-01",
    "LIFO BackHandler priority guards and OnBackInvokedCallback",
    "Missing LIFO BackHandler priority guards"
)

gesture01_check = (
    "detectVerticalDragGestures" in fullscreen_lyrics
    and "detectDragGestures" in mini_player
    and "HorizontalPager" in full_player
    and "showHeartBurst" in full_player
    and "combinedClickable" in track_item
    and "detectHorizontalDragGestures" in queue_sheet
    and "HorizontalPager" in library_screen
    and "detectHorizontalDragGestures" in search_screen
)
suite.assert_true(
    gesture01_check,
    "GESTURE-01",
    "Touchscreen gesture handlers present across sheets and screens",
    "Missing one or more touchscreen gesture handlers"
)

cargo_toml = suite.read_file(f"{RUST_CORE_DIR}/Cargo.toml")
sanitizer_rs = suite.read_file(f"{RUST_CORE_DIR}/src/sanitizer.rs")
build_gradle = suite.read_file("app/build.gradle.kts")
proguard_rules = suite.read_file("app/proguard-rules.pro")
update_mgr = suite.read_file(f"{JAVA_ROOT}/data/update/UpdateManager.kt")

size01_check = (
    bool(cargo_toml)
    and "unicode-perl" not in cargo_toml
    and "strip_bracketed_noise" in sanitizer_rs
    and "isUniversalApk = true" in build_gradle
    and "androidx.appcompat:appcompat" not in build_gradle
    and "-repackageclasses" in proguard_rules
    and "resolveDevicePrimaryAbi" in update_mgr
)
suite.assert_true(
    size01_check,
    "SIZE-01",
    "APK size compression and auto-ABI UpdateManager markers present",
    "Missing APK size compression or auto-ABI update components"
)

theme_kt = suite.read_file(f"{JAVA_ROOT}/ui/theme/Theme.kt")
taste_mgr = suite.read_file(taste_mgr_path if os.path.exists(os.path.join(ROOT_DIR, taste_mgr_path)) else history_store_path)
v3812_check = (
    "unwrap_netease_json_line" in liriqo_rs
    and "unwrapNetEaseJsonText" in lrc_parser
    and "sanitizeLines" in lrc_parser
    and "pagerMotionBlurTransition" in theme_kt
    and "contentKey = { it.id }" in full_player
    and "contentKey = { it.id }" in mini_player
    and "player_fav_icon_morph" in full_player
    and "progressProvider = { viewModel.getProgress() }" in main_activity
    and "artworkBreathingScale" not in full_player
    and "miniArtScale" not in mini_player
    and "bgRecedeScale" not in main_activity
    and ("3_000L" in taste_mgr or "3000L" in taste_mgr)
)
suite.assert_true(
    v3812_check,
    "KURO-V3812-01",
    "Lyrics filter, pager blur, morph, and 3s history dedup markers present",
    "Missing one or more v3.8.12/v4.0.1 remediation components"
)

innertube_rs = suite.read_file(f"{RUST_CORE_DIR}/src/innertube.rs")
v3816_check = (
    "hasNextMediaItem(): Boolean = true" in service
    and "hasPreviousMediaItem(): Boolean = true" in service
    and "CUSTOM_ACTION_FAVORITE" in service
    and "CUSTOM_ACTION_REPEAT" in service
    and "handlePreviousOrRestart" in service
    and "lastSkipPreviousTapWallMs" in music_vm
    and "playlistPanelVideoWrapperRenderer" in innertube_rs
    and "playlistPanelVideoWrapperRenderer" in music_repo
    and "_currentIndex.value != nextIndex" in player_queue
    and "widget_repeat" in widget_square_xml
    and "ACTION_REPEAT" in widgets
)
suite.assert_true(
    v3816_check,
    "KURO-V3816-01",
    "MediaSession transport, custom buttons, double-tap previous, and wrapper-aware Automix",
    "Missing one or more notification/playback fixes"
)

print(f"\n{Colors.BLUE}{Colors.BOLD}======================================================================{Colors.RESET}")
print(f"{Colors.BOLD}   VERIFICATION SUITE SUMMARY{Colors.RESET}")
print(f"   Total Tests Executed : {suite.total}")
print(f"   Passed Tests         : {Colors.GREEN}{suite.passed}{Colors.RESET}")
print(f"   Failed Tests         : {Colors.RED if suite.failed > 0 else Colors.GREEN}{suite.failed}{Colors.RESET}")
print(f"{Colors.BLUE}{Colors.BOLD}======================================================================{Colors.RESET}\n")

if suite.failed == 0:
    print(f"{Colors.GREEN}{Colors.BOLD}>>> VERDICT: ALL STATIC & SELF-CHECKS PASSED (build/unit tests not run here).{Colors.RESET}\n")
    sys.exit(0)
else:
    print(f"{Colors.RED}{Colors.BOLD}>>> VERDICT: {suite.failed} TESTS FAILED. INVESTIGATION REQUIRED.{Colors.RESET}\n")
    sys.exit(1)
