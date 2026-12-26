-- Keep existing pod locations on the node even when new jobs use shared storage.
ALTER TABLE dinky_job_log_pod ADD COLUMN storage_mode VARCHAR(16) NOT NULL DEFAULT 'AGENT';
ALTER TABLE dinky_job_log_pod ADD COLUMN storage_subdir VARCHAR(512);

-- Empty table falls back to the deployment's application configuration.
CREATE TABLE dinky_job_log_settings (
    id INT NOT NULL PRIMARY KEY,
    enabled_flag INT NOT NULL,
    storage_mode VARCHAR(16) NOT NULL,
    agent_port INT NOT NULL,
    agent_scheme VARCHAR(8) NOT NULL,
    agent_root VARCHAR(512) NOT NULL,
    agent_token_enc VARCHAR(1024),
    nfs_subdir VARCHAR(512) NOT NULL,
    nfs_claim VARCHAR(253) NOT NULL,
    directory_template VARCHAR(256) NOT NULL,
    connect_timeout_ms INT NOT NULL,
    read_timeout_ms INT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
