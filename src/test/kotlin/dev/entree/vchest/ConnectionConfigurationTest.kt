package dev.entree.vchest

import com.mysql.cj.conf.ConnectionUrl
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mockConstruction
import java.nio.file.Path
import java.util.*
import java.util.logging.Logger

class ConnectionConfigurationTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `SQLite stores its database inside the configured data directory`() {
        val context = JDBCContext.ofSqlite(Logger.getAnonymousLogger(), "chest", directory.toFile())
        JDBCUtils.getDataSource(context).use { source ->
            val actual = source.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA database_list").use { rows ->
                        assertTrue(rows.next())
                        Path.of(rows.getString("file")).toAbsolutePath().normalize()
                    }
                }
            }
            assertEquals(directory.resolve("chest.db").toAbsolutePath().normalize(), actual,
                "Encoding path separators must not redirect SQLite to a relative filename")
        }
    }

    @Test
    fun `MySQL connections keep the configured unencrypted transport`() {
        val properties = mysqlConnectionProperties()
        assertAll(
            { assertEquals("false", properties.getProperty("useSSL")) },
            { assertEquals("true", properties.getProperty("allowPublicKeyRetrieval")) },
            { assertNull(properties.getProperty("sslMode"), "sslMode would override useSSL") }
        )
    }

    @Test
    fun `MySQL uses affected rows so an unchanged lock update is not a success`() {
        assertEquals("true", mysqlConnectionProperties().getProperty("useAffectedRows"))
    }

    @Test
    fun `MySQL keeps credentials out of the URL, sets timeouts, and brackets IPv6 hosts`() {
        val ipv6 = mysqlConfiguration(host = "2001:db8::1", username = "secret-user", password = "secret-password")
        val bracketed = mysqlConfiguration(host = "[::1]")
        val properties = connectionProperties(ipv6)
        assertAll(
            { assertFalse("secret-user" in ipv6.jdbcUrl, "Credentials must not appear in the JDBC URL") },
            { assertFalse("secret-password" in ipv6.jdbcUrl, "Credentials must not appear in the JDBC URL") },
            { assertEquals("secret-user", ipv6.username) },
            { assertEquals("secret-password", ipv6.password) },
            { assertTrue(ipv6.jdbcUrl.startsWith("jdbc:mysql://[2001:db8::1]:3306/"), ipv6.jdbcUrl) },
            { assertTrue(bracketed.jdbcUrl.startsWith("jdbc:mysql://[::1]:3306/"), bracketed.jdbcUrl) },
            { assertEquals("10000", properties.getProperty("connectTimeout")) },
            { assertEquals("30000", properties.getProperty("socketTimeout")) }
        )
    }

    private fun mysqlConnectionProperties(): Properties = connectionProperties(mysqlConfiguration())

    private fun connectionProperties(configuration: HikariConfig): Properties =
        ConnectionUrl.getConnectionUrlInstance(configuration.jdbcUrl, null)
            .connectionArgumentsAsProperties.apply { putAll(configuration.dataSourceProperties) }

    private fun mysqlConfiguration(
        host: String = "localhost",
        username: String = "test",
        password: String = "test-password",
    ): HikariConfig {
        lateinit var configuration: HikariConfig
        mockConstruction(HikariDataSource::class.java) { _, context ->
            configuration = context.arguments().single() as HikariConfig
        }.use {
            JDBCUtils.getDataSource(JDBCContext.ofMySQL(
                Logger.getAnonymousLogger(), host, "3306", username, password, "mc_virtual_chest"
            )).close()
            return configuration
        }
    }
}
