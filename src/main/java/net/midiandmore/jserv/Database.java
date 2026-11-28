package net.midiandmore.jserv;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/** Central JDBC access shared by all services (SQLite or PostgreSQL). */
public final class Database implements AutoCloseable {
    private final String url;
    private final Properties properties = new Properties();
    private final boolean sqlite;
    private HikariDataSource pool;

    /** Reads the keys {@code type}, {@code path}, {@code url}, {@code username} and {@code password}. */
    public static Database fromOptions(Map<String, String> options) {
        return new Database(options);
    }

    static Database pooledFromOptions(Map<String, String> options) {
        Database database = new Database(options);
        if (!database.sqlite) {
            HikariDataSource pool = new HikariDataSource();
            pool.setJdbcUrl(database.url);
            pool.setDataSourceProperties(database.properties);
            pool.setMaximumPoolSize(10);
            pool.setMinimumIdle(0);
            database.pool = pool;
        }
        return database;
    }

    /** Same as {@link #fromOptions} for the legacy per-service {@code storage.*} option names. */
    static Database fromServiceOptions(Map<String, String> serviceOptions) {
        Map<String, String> options = new java.util.HashMap<>();
        serviceOptions.forEach((key, value) -> {
            if (key.startsWith("storage.")) {
                options.put(key.substring("storage.".length()), value);
            }
        });
        return new Database(options);
    }

    private Database(Map<String, String> options) {
        String type = options.getOrDefault("type", "sqlite").toLowerCase(Locale.ROOT);
        if ("sqlite".equals(type)) {
            String path = options.getOrDefault("path", "data/jserv.db");
            if (path.isBlank()) {
                throw new IllegalArgumentException("SQLite database path must not be blank");
            }
            Path database = Path.of(path);
            Path parent = database.toAbsolutePath().getParent();
            try {
                if (parent != null) {
                    Files.createDirectories(parent);
                }
            } catch (java.io.IOException ex) {
                throw new IllegalStateException("Could not create database directory", ex);
            }
            url = "jdbc:sqlite:" + database;
            sqlite = true;
        } else if ("postgresql".equals(type)) {
            url = options.getOrDefault("url", "");
            if (!url.startsWith("jdbc:postgresql:")) {
                throw new IllegalArgumentException("PostgreSQL database url must use jdbc:postgresql:");
            }
            String username = options.get("username");
            String password = options.get("password");
            if (username != null && !username.isBlank()) {
                properties.setProperty("user", username);
            }
            if (password != null) {
                properties.setProperty("password", password);
            }
            sqlite = false;
        } else {
            throw new IllegalArgumentException("Unsupported database type: " + type);
        }
    }

    public boolean sqlite() {
        return sqlite;
    }

    public Connection open() throws SQLException {
        Connection connection = pool == null
                ? DriverManager.getConnection(url, properties) : pool.getConnection();
        if (sqlite) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA foreign_keys = ON");
            } catch (SQLException ex) {
                connection.close();
                throw ex;
            }
        }
        return connection;
    }

    @Override
    public void close() {
        if (pool != null) {
            pool.close();
        }
    }

    /** Column definition for an auto-incrementing integer primary key. */
    String autoIncrementKey() {
        return sqlite ? "INTEGER PRIMARY KEY AUTOINCREMENT" : "SERIAL PRIMARY KEY";
    }
}
