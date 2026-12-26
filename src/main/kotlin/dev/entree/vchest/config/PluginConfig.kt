package dev.entree.vchest.config

import kotlinx.serialization.Serializable

@Serializable
data class PluginConfig(
    val dbProtocol: String = "sqlite",
    val dbHost: String = "localhost",
    val dbPort: Int = 3306,
    val dbUsername: String = "root",
    val dbPassword: String = System.getenv("MYSQL_PW") ?: "password",
    val chestTitle: String = "Chest %num%",
    val chestSizeRow: Int = 6,
    val noPermissionMessage: String = "§cNo permission: %perm%",
    val alreadyOpenedChestMessage: String = "§cThis chest is already open(locked)!",
    val overrideLocale: String = "",
) {
    /** Describes every setting that makes the database unusable. Empty if there is none. */
    fun validate(): List<String> = buildList {
        if (dbProtocol != "sqlite" && dbProtocol != "mysql") {
            add("dbProtocol must be 'sqlite' or 'mysql', but it is '$dbProtocol'")
        }
        if (dbProtocol == "mysql" && dbPort !in 1..65535) {
            add("dbPort must be between 1 and 65535, but it is $dbPort")
        }
    }

    /** The connection settings only matter for MySQL. */
    fun usesSameDatabase(other: PluginConfig): Boolean {
        if (dbProtocol != other.dbProtocol) return false
        return dbProtocol != "mysql" ||
                (dbHost == other.dbHost && dbPort == other.dbPort &&
                        dbUsername == other.dbUsername && dbPassword == other.dbPassword)
    }

    companion object {
        const val dbName: String = "mc_virtual_chest"

        /** For example-config.yml. The password is given here because its default may come from the environment. */
        val example: PluginConfig = PluginConfig(dbPassword = "password")
    }
}
