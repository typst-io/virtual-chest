-- MySQL cannot roll back DDL, so every statement here must be safe to run again.
CREATE TABLE IF NOT EXISTS chest_recovery
(
    recovery_id          CHAR(36)    NOT NULL, -- ID of the expired lease
    recovery_slot        INTEGER     NOT NULL,
    recovery_player_uuid VARCHAR(36) NOT NULL,
    recovery_chest_num   INTEGER     NOT NULL,
    recovery_item_bytes  MEDIUMBLOB  NOT NULL,
    recovery_moved_at    TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (recovery_id, recovery_slot),
    INDEX (recovery_player_uuid)
);

ALTER TABLE chest
    MODIFY COLUMN chest_expires_at TIMESTAMP NULL DEFAULT NULL;

ALTER TABLE player
    MODIFY COLUMN player_name VARCHAR(64) NOT NULL;
