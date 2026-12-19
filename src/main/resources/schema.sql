CREATE TABLE IF NOT EXISTS sessions (
    session_id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    created_at TEXT NOT NULL DEFAULT (datetime('now')),
    last_active_at TEXT NOT NULL DEFAULT (datetime('now')),
    message_count INTEGER NOT NULL DEFAULT 0,
    summary TEXT,
    pinned INTEGER NOT NULL DEFAULT 0,
    pinned_at TEXT
);

CREATE TABLE IF NOT EXISTS messages (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id TEXT NOT NULL,
    role TEXT NOT NULL,
    content TEXT NOT NULL,
    citations TEXT,
    thinking TEXT,
    thinking_seconds INTEGER,
    thinking_duration_ms INTEGER,
    search_results TEXT,
    attachments TEXT,
    agent_steps TEXT,
    interrupted INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL DEFAULT (datetime('now')),
    FOREIGN KEY (session_id) REFERENCES sessions(session_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS documents (
    doc_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    source TEXT,
    upload_time TEXT NOT NULL DEFAULT (datetime('now')),
    chunk_count INTEGER NOT NULL DEFAULT 0,
    file_hash TEXT NOT NULL DEFAULT '',
    file_path TEXT NOT NULL DEFAULT '',
    folder_id TEXT,
    sort_order INTEGER NOT NULL DEFAULT 0,
    import_url TEXT,
    import_time TEXT,
    process_status TEXT,
    process_stage TEXT,
    process_progress INTEGER,
    process_error TEXT,
    process_started_at TEXT,
    process_finished_at TEXT,
    file_size INTEGER
);

CREATE TABLE IF NOT EXISTS knowledge_folders (
    folder_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    sort_order INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL DEFAULT (datetime('now'))
);

-- 文档切片在 Milvus 中的显示顺序：编辑切片会生成新主键，需要单独记录原始顺序
CREATE TABLE IF NOT EXISTS chunk_order (
    doc_id TEXT NOT NULL,
    milvus_id INTEGER NOT NULL,
    position INTEGER NOT NULL,
    PRIMARY KEY (doc_id, milvus_id)
);
