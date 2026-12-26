# VirtualChest

A Bukkit plugin that provides virtual chests for players, specialized for multi-instance environments using a lease-based distributed lock with a heartbeat.

## Regression tests

Run `./gradlew test mysqlTest --continue` to execute the regression reproductions. MySQL tests start a disposable server using Docker, or a local `mysqld` executable selected by `MYSQL_TEST_MYSQLD`.

## Changelogs

### 3.0.0
- breaking(db): the database schema changes. Back up the database, and update all servers that share it at the same time
- breaking(sqlite): the database is stored in the plugin folder. The old one in the server directory is copied on the first start
- breaking(command): removed the aliases `/상자`, `/가방`, and `/배낭` to avoid conflicts with other plugins. Use `/창고`
- breaking(api):
  - `ChestRepository` methods for opening, saving, and renewing chests require a lease ID
  - removed `ChestCommand.saveChest`, `ChestPlugin.lastTick`, `JDBCContext.ofMariaDB`, and `PluginConfig.locale`
  - removed the `config` parameter of `ChestCommand.register`
  - `SlotDAO.equals` and `hashCode` compare the contents of `itemBytes`
- feat: `/chest recovery` for items of chests that were open when a server crashed. These items are no longer returned automatically
- fix: items lost or duplicated by failed saves, shutdowns, expired leases, and config reloads
- fix: a chest with unreadable items is not opened, instead of losing those items
- fix: items that do not fit in `chestSizeRow` stay stored, instead of being given to the player who opens the chest
- fix: `/chest migration` keeps the owners of the items and reports success only after the data is written
- fix(config): invalid settings are rejected, and changed MySQL settings are applied without a restart

### 2.1.1
- fix: error log on closing server

### 2.1.0
- feat(api): OpenChestContext for customTitle/onClose

### 2.0.1
- fix: the case using '%' character in mysql id/pw using url encoder

### 2.0.0
- fix!: race condition on openChest using a lease-based lock with heartbeat.
- fix: set username/password via HikariConfig to prevent malformed JDBC URLs when password contains '%' by @SkyAsa2256
- feat(config): add message `alreadyOpenedChestMessage`

## Commands

- `/chest <chest-num>`: Opens your chest with the given number.  
  Requires `virtualchest.chest.<chestnum>` for chests beyond the first.  
  The first chest is allowed by default; to disable it, explicitly deny `virtualchest.chest.1`.

- `/chest open <player> <chest-num>`: Opens the specified player's chest.  
  Requires `virtualchest.op`. The player must be online.

- `/chest migration <datatype>`: Migrates data from the type set in the config to the given type (`sqlite`, `mysql`).  
  Requires `virtualchest.op`. The target database must not be in use.  
  To switch the data source afterward, change `dbProtocol` in the config. Changes made between the migration and the switch are not copied.

- `/chest recovery <player> [recovery-id]`: Lists the items kept for the player, or puts one record back into its chest.  
  Requires `virtualchest.op`. The player must be online, and the chest must be closed and empty.  
  If a server crashes while a chest is open, its stored items are kept here the next time the chest is opened, and the chest looks empty.  
  **Restoring duplicates items that the player had already taken out before the crash.** Check this first.

## Config

The `config.yml` is reloaded when you save the file. If it is invalid, or the new database cannot be reached, the error is logged and the previous settings stay in use.

Changing `dbProtocol` or the MySQL settings does not move any data; use `/chest migration` for that. The database cannot be changed while a migration is running.

The connection to MySQL is not encrypted. Use it only over a trusted network.

- `dbProtocol`: Data source used by the plugin. Available: `sqlite`, `mysql`
- `dbHost`: MySQL host
- `dbPort`: MySQL port
- `dbUsername`: MySQL username
- `dbPassword`: MySQL password (defaults to system env `MYSQL_PW`)
- `chestTitle`: Title of the chest inventory
- `chestSizeRow`: Number of rows in the chest inventory
- `noPermissionMessage`: Message shown when using `/chest <chest-num>` without permission
- `alreadyOpenedChestMessage`: Message shown when the chest was locked
- `overrideLocale`: Override locale — `ko_kr`, `en_us`

## API

### Events

- `dev.entree.vchest.api.ChestOpenEvent`: Fires when a player tries to open a chest.
