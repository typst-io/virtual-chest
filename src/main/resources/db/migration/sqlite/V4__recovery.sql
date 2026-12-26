CREATE TABLE IF NOT EXISTS chest_recovery
(
    recovery_id          CHAR(36)    NOT NULL, -- ID of the expired lease
    recovery_slot        INTEGER     NOT NULL,
    recovery_player_uuid VARCHAR(36) NOT NULL,
    recovery_chest_num   INTEGER     NOT NULL,
    recovery_item_bytes  BLOB        NOT NULL,
    recovery_moved_at    TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (recovery_id, recovery_slot)
);

CREATE INDEX IF NOT EXISTS chest_recovery_player ON chest_recovery (recovery_player_uuid);
CREATE INDEX IF NOT EXISTS slot_chest ON slot (slot_player_id, slot_chest_num);
