package pers.clare.polarbearcache;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

final class MySqlBenchmarkSource implements AutoCloseable {
    private final List<Connection> connections = new ArrayList<>();
    private final List<PreparedStatement> lookups = new ArrayList<>();

    long[] prepare(int workers, int samples) throws SQLException {
        String url = System.getenv().getOrDefault("PBC_BENCHMARK_JDBC_URL", "");
        if (url.isBlank()) {
            throw new IllegalArgumentException("Set PBC_BENCHMARK_JDBC_URL to a MySQL JDBC URL");
        }
        String table = System.getenv().getOrDefault("PBC_BENCHMARK_JDBC_TABLE", "");
        if (!table.matches("[A-Za-z_][A-Za-z0-9_]*\\.[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("Set PBC_BENCHMARK_JDBC_TABLE to schema.table");
        }
        String qualifiedTable = "`" + table.replace(".", "`.`") + "`";
        String lookupSql = """
                SELECT CONCAT(CAST(id AS CHAR), ':', REPEAT('x', 1023 - CHAR_LENGTH(CAST(id AS CHAR))))
                FROM %s WHERE id = ?
                """.formatted(qualifiedTable);
        for (int worker = 0; worker < workers; worker++) {
            Connection connection = DriverManager.getConnection(url,
                    System.getenv().getOrDefault("PBC_BENCHMARK_JDBC_USER", ""),
                    System.getenv().getOrDefault("PBC_BENCHMARK_JDBC_PASSWORD", ""));
            connections.add(connection);
            connection.setReadOnly(true);
            lookups.add(connection.prepareStatement(lookupSql));
        }

        String sampleSql = "SELECT id FROM " + qualifiedTable + " ORDER BY id DESC LIMIT ?";
        try (PreparedStatement statement = connections.get(0).prepareStatement(sampleSql)) {
            statement.setInt(1, samples);
            try (ResultSet rows = statement.executeQuery()) {
                long[] ids = new long[samples];
                for (int index = 0; index < samples; index++) {
                    if (!rows.next()) {
                        throw new SQLException("The benchmark table needs at least " + samples + " rows");
                    }
                    ids[index] = rows.getLong(1);
                }
                return ids;
            }
        }
    }

    String select(int worker, long id) throws SQLException {
        PreparedStatement statement = lookups.get(worker);
        statement.setLong(1, id);
        try (ResultSet row = statement.executeQuery()) {
            if (!row.next()) {
                throw new SQLException("A sampled row is unavailable during the benchmark");
            }
            return row.getString(1);
        }
    }

    @Override
    public void close() throws SQLException {
        SQLException failure = null;
        for (Connection connection : connections) {
            try {
                connection.close();
            } catch (SQLException error) {
                if (failure == null) {
                    failure = error;
                } else {
                    failure.addSuppressed(error);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
