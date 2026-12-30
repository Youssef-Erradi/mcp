/*
 ** Oracle Database MCP Toolkit version 1.0.0
 **
 ** Copyright (c) 2026 Oracle and/or its affiliates.
 ** Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */

package com.oracle.database.mcptoolkit.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oracle.database.mcptoolkit.LoadedConstants;
import com.oracle.database.mcptoolkit.ServerConfig;
import com.oracle.database.mcptoolkit.oauth.AuthenticatedPrincipal;
import com.oracle.database.mcptoolkit.oauth.EndUserSecurityContextHolder;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;

import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.oracle.database.mcptoolkit.Utils.*;

/**
 * Provides a set of database operator tools for various database operations.
 *
 * <p>The available tools are:</p>
 * <ul>
 *   <li><strong>read-query</strong>: Execute SELECT queries and return JSON results.</li>
 *   <li><strong>write-query</strong>: Execute DML/DDL statements.</li>
 *   <li><strong>table</strong>: Manage database tables (create, drop, list, describe).</li>
 *   <li><strong>transaction</strong>: Manage JDBC transactions (start, resume, commit, rollback).</li>
 *   <li><strong>db-ping</strong>: Check database connectivity and latency.</li>
 *   <li><strong>db-metrics-range</strong>: Retrieve Oracle performance metrics from V$SYSSTAT.</li>
 *   <li><strong>explain-plan</strong>: Generate and explain Oracle SQL execution plans (static or dynamic).</li>
 * </ul>
 */
public final class DatabaseOperatorTools {

  private static final Pattern SELECT_VERB = Pattern.compile("^SELECT\\b", Pattern.CASE_INSENSITIVE);
  private static final OwnedTransactionRegistry TX = new OwnedTransactionRegistry(
          Duration.ofSeconds(LoadedConstants.DB_TRANSACTION_IDLE_TIMEOUT_SECONDS),
          Duration.ofSeconds(LoadedConstants.DB_TRANSACTION_MAX_LIFETIME_SECONDS),
          LoadedConstants.DB_MAX_TRANSACTIONS_PER_USER);
  private static final ScheduledExecutorService TX_CLEANER = Executors.newSingleThreadScheduledExecutor(runnable -> {
    Thread thread = new Thread(runnable, "database-transaction-cleaner");
    thread.setDaemon(true);
    return thread;
  });

  static {
    long interval = Math.max(1, Math.min(30, LoadedConstants.DB_TRANSACTION_IDLE_TIMEOUT_SECONDS));
    TX_CLEANER.scheduleAtFixedRate(TX::cleanupExpired, interval, interval, TimeUnit.SECONDS);
  }

  private DatabaseOperatorTools() {}

  /**
   * Returns a list of database operator tool specifications based on the provided server configuration.
   * The returned tools are used for various database operations such as executing queries, managing transactions,
   * and retrieving database metrics.
   *
   * <p>The tools returned include:</p>
   * <ul>
   *   <li><strong>read-query</strong>: Execute SELECT queries and return JSON results.</li>
   *   <li><strong>write-query</strong>: Execute DML/DDL statements.</li>
   *   <li><strong>table</strong>: Manage database tables (create, drop, list, describe).</li>
   *   <li><strong>transaction</strong>: Manage JDBC transactions (start, resume, commit, rollback).</li>
   *   <li><strong>db-ping</strong>: Check database connectivity and latency.</li>
   *   <li><strong>db-metrics-range</strong>: Retrieve Oracle performance metrics from V$SYSSTAT.</li>
   *   <li><strong>explain-plan</strong>: Generate and explain Oracle SQL execution plans (static or dynamic).</li>
   * </ul>
   *
   * <p>A shutdown hook is added to clean up any active transactions when the JVM shuts down.</p>
   *
   * @param config the server configuration to use for database connections
   * @return a list of tool specifications for database operations
   */
  public static List<McpServerFeatures.SyncToolSpecification> getTools(ServerConfig config) {
    List<McpServerFeatures.SyncToolSpecification> tools = new ArrayList<>();

    tools.add(getReadQueryTool(config));
    tools.add(getWriteQueryTool(config));
    tools.add(getTransactionTool(config));
    tools.add(getTableManagementTool(config));
    tools.add(getDbPingTool(config));
    tools.add(getDbSessionContextTool(config));
    tools.add(getDbMetricsTool(config));
    tools.add(getExplainAndExecutePlanTool(config));

    // Add shutdown hook to clean up transactions
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      TX.closeAll();
      TX_CLEANER.shutdownNow();
    }));

    return tools;
  }

  private static McpServerFeatures.SyncToolSpecification getReadQueryTool(ServerConfig config) {
    return McpServerFeatures.SyncToolSpecification.builder()
      .tool(McpSchema.Tool.builder()
         .name("read-query")
         .title("Read Query")
         .description("Run a SELECT and return rows as JSON. (Optionally accepts txId to run inside an open transaction.)")
         .inputSchema(jsonSchema(ToolSchemas.SQL_ONLY))
         .build())
      .callHandler((exchange, callReq) -> tryCall(() -> {
        try (DatabaseOperatorTools.ConnLease lease = acquireConnection(config, callReq.arguments().get("txId"))) {
          Connection c = lease.c;
          String sql = String.valueOf(callReq.arguments().get("sql"));
          if (!looksSelect(sql)) {
            return new McpSchema.CallToolResult("Only SELECT is allowed", true);
          }
          var rows = rsToList(c.createStatement().executeQuery(sql));
          return McpSchema.CallToolResult.builder()
                  .structuredContent(Map.of("rows", rows, "rowCount", rows.size()))
                  .addTextContent(new ObjectMapper().writeValueAsString(rows))
                  .build();
        }
      }))
    .build();
  }

  private static McpServerFeatures.SyncToolSpecification getWriteQueryTool(ServerConfig config) {
    return McpServerFeatures.SyncToolSpecification.builder()
      .tool(McpSchema.Tool.builder()
         .name("write-query")
         .title("Write Query")
         .description("Execute DML (inside a transaction if txId is provided) or DML/DDL in autocommit mode.")
         .inputSchema(jsonSchema(ToolSchemas.SQL_ONLY))
         .build())
      .callHandler((exchange, callReq) -> tryCall(() -> {
        try (DatabaseOperatorTools.ConnLease lease = acquireConnection(config, callReq.arguments().get("txId"))) {
          Connection c = lease.c;
          String sql = String.valueOf(callReq.arguments().get("sql"));
          boolean inTx = !lease.closeOnExit;
          if (inTx && isDdl(sql)) {
            return new McpSchema.CallToolResult(
                    "DDL is not allowed inside a transaction. Run this statement without txId.", true);
          }
          int n = execUpdate(c, sql);
          return McpSchema.CallToolResult.builder()
                  .structuredContent(Map.of("updateCount", n))
                  .addTextContent("{\"updateCount\":" + n + "}")
                  .build();
        }
      }))
    .build();
  }

  private static McpServerFeatures.SyncToolSpecification getTableManagementTool(ServerConfig config) {
    return McpServerFeatures.SyncToolSpecification.builder()
      .tool(McpSchema.Tool.builder()
         .name("table")
         .title("Table Management")
         .description("Manage database tables. action=create (needs sql), drop (needs table), list (no args), describe (needs table).")
         .inputSchema(jsonSchema(ToolSchemas.TABLE_MANAGEMENT))
         .build())
      .callHandler((exchange, callReq) -> {
        String action = String.valueOf(callReq.arguments().getOrDefault("action", ""));
        return switch (action) {
          case "create" -> tryCall(() -> {
            try (Connection c = openConnection(config, null)) {
              String sql = String.valueOf(callReq.arguments().get("sql"));
              execUpdate(c, sql);
              return new McpSchema.CallToolResult("OK", false);
            }
          });
          case "drop" -> tryCall(() -> {
            try (Connection c = openConnection(config, null)) {
              String table = String.valueOf(callReq.arguments().get("table"));
              int updateCount = execUpdate(c, "DROP TABLE " + quoteIdent(table));
              return McpSchema.CallToolResult.builder()
                      .structuredContent(Map.of("updateCount", updateCount, "table", table))
                      .addTextContent("OK")
                      .build();
            }
          });
          case "list" -> tryCall(() -> {
            try (Connection c = openConnection(config, null)) {
              DatabaseMetaData md = c.getMetaData();
              String schema = Optional.ofNullable(c.getSchema())
                      .orElseGet(() -> {
                        try {
                          return md.getUserName();
                        } catch (SQLException e) {
                          return null;
                        }
                      });
              if (schema != null)
                schema = schema.toUpperCase(Locale.ROOT);
              List<Map<String,Object>> tables = new ArrayList<>();
              List<Map<String,Object>> synonyms = new ArrayList<>();
              try (ResultSet rs = md.getTables(null, schema, "%", new String[]{"TABLE", "SYNONYM"})) {
                while (rs.next()) {
                  Map<String,Object> row = new LinkedHashMap<>();
                  row.put("owner", rs.getString("TABLE_SCHEM"));
                  row.put("name", rs.getString("TABLE_NAME"));
                  row.put("kind", rs.getString("TABLE_TYPE"));
                  row.put("comment", rs.getString("REMARKS"));
                  String kind = String.valueOf(row.get("kind"));
                  if ("SYNONYM".equalsIgnoreCase(kind)) {
                    synonyms.add(row);
                  } else {
                    tables.add(row);
                  }
                }
              }
              Map<String,Object> payload = Map.of(
                      "schema", schema,
                      "counts", Map.of("tables", tables.size(), "synonyms", synonyms.size()),
                      "tables", tables,
                      "synonyms", synonyms
              );
              return McpSchema.CallToolResult.builder()
                      .structuredContent(payload)
                      .addTextContent(new ObjectMapper().writeValueAsString(payload))
                      .build();
            }
          });
          case "describe" -> tryCall(() -> {
            try (Connection c = openConnection(config, null)) {
              String table = String.valueOf(callReq.arguments().get("table"));
              if (table == null || table.isBlank()) {
                return new McpSchema.CallToolResult("'table' is required for action=describe", true);
              }
              DatabaseMetaData md = c.getMetaData();
              String schema = Optional.ofNullable(c.getSchema())
                      .orElseGet(() -> {
                        try {
                          return md.getUserName();
                        } catch (SQLException e) {
                          return null;
                        }
                      });
              if (schema != null)
                schema = schema.toUpperCase(Locale.ROOT);
              String tableName = table.toUpperCase(Locale.ROOT);
              List<Map<String,Object>> rows = new ArrayList<>();
              try (ResultSet rs = md.getColumns(null, schema, tableName, "%")) {
                while (rs.next()) {
                  int ordinal = rs.getInt("ORDINAL_POSITION");
                  String colName = rs.getString("COLUMN_NAME");
                  String typeName = rs.getString("TYPE_NAME");
                  int colSize = rs.getInt("COLUMN_SIZE");
                  int precision = rs.getInt("COLUMN_SIZE");
                  int scale = rs.getInt("DECIMAL_DIGITS");
                  int nullableFlag = rs.getInt("NULLABLE");
                  String remarks = rs.getString("REMARKS");
                  String nullableYN = (nullableFlag == DatabaseMetaData.columnNullable) ? "Y" : "N";
                  if (remarks == null)
                    remarks = "";
                  Map<String,Object> row = new LinkedHashMap<>();
                  row.put("COLUMN_ID", ordinal);
                  row.put("COLUMN_NAME", colName);
                  row.put("DATA_TYPE", typeName);
                  row.put("DATA_LENGTH", colSize);
                  row.put("DATA_PRECISION", (scale >= 0 && precision > 0) ? precision : null);
                  row.put("DATA_SCALE", (scale >= 0) ? scale : null);
                  row.put("NULLABLE", nullableYN);
                  row.put("COMMENTS", remarks);
                  rows.add(row);
                }
              }
              rows.sort(Comparator.comparingInt(m -> ((Number)m.get("COLUMN_ID")).intValue()));
              return McpSchema.CallToolResult.builder()
                      .structuredContent(Map.of("columns", rows))
                      .addTextContent(new ObjectMapper().writeValueAsString(rows))
                      .build();
            }
          });
          default -> new McpSchema.CallToolResult(
                  "Unknown action '" + action + "'. Must be one of: create, drop, list, describe", true);
        };
      })
    .build();
  }

  private static McpServerFeatures.SyncToolSpecification getTransactionTool(ServerConfig config) {
    return McpServerFeatures.SyncToolSpecification.builder()
      .tool(McpSchema.Tool.builder()
         .name("transaction")
         .title("Transaction")
         .description("Manage JDBC transactions. Use action=start to begin (returns txId), resume to verify, commit to commit, rollback to rollback.")
         .inputSchema(jsonSchema(ToolSchemas.TRANSACTION))
         .build())
      .callHandler((exchange, callReq) -> {
        String action = String.valueOf(callReq.arguments().getOrDefault("action", ""));
        String txId = callReq.arguments().get("txId") != null ? String.valueOf(callReq.arguments().get("txId")) : null;
        return switch (action) {
          case "start" -> tryCall(() -> {
            Connection c = openConnection(config, null);
            String newTxId;
            try {
              newTxId = TX.start(currentTransactionOwner(), c);
            } catch (Exception e) {
              try { c.close(); } catch (Exception ignored) {}
              throw e;
            }
            return McpSchema.CallToolResult.builder()
                    .structuredContent(Map.of("txId", newTxId))
                    .addTextContent("{\"txId\":\"" + newTxId + "\"}")
                    .build();
          });
          case "resume" -> tryCall(() -> {
            if (txId == null) {
              return new McpSchema.CallToolResult("'txId' is required for action=resume", true);
            }
            if (TX.isActive(currentTransactionOwner(), txId)) {
              return new McpSchema.CallToolResult("{\"ok\":true}", false);
            }
            return new McpSchema.CallToolResult("Unknown transaction", true);
          });
          case "commit" -> tryCall(() -> {
            if (txId == null) {
              return new McpSchema.CallToolResult("'txId' is required for action=commit", true);
            }
            TX.commit(currentTransactionOwner(), txId);
            return new McpSchema.CallToolResult("{\"ok\":true}", false);
          });
          case "rollback" -> tryCall(() -> {
            if (txId == null) {
              return new McpSchema.CallToolResult("'txId' is required for action=rollback", true);
            }
            TX.rollback(currentTransactionOwner(), txId);
            return new McpSchema.CallToolResult("{\"ok\":true}", false);
          });
          default -> new McpSchema.CallToolResult(
                  "Unknown action '" + action + "'. Must be one of: start, resume, commit, rollback", true);
        };
      })
    .build();
  }

  private static McpServerFeatures.SyncToolSpecification getDbPingTool(ServerConfig config) {
    return McpServerFeatures.SyncToolSpecification.builder()
      .tool(McpSchema.Tool.builder()
         .name("db-ping")
         .title("DB Ping")
         .description("Checks connectivity and round-trip latency; returns user, schema, DB name, and version.")
         .inputSchema(jsonSchema(ToolSchemas.NO_INPUT_SCHEMA))
         .build())
      .callHandler((exchange, callReq) -> tryCall(() -> {
        long connStart = System.nanoTime();
        try (Connection c = openConnection(config, null)) {
          long connectMs = (System.nanoTime() - connStart) / 1_000_000L;
          long rtStart = System.nanoTime();
          String user = null, schema = null, dbName = null, dbTime = null;
          try (PreparedStatement ps = c.prepareStatement(SqlQueries.DB_PING_QUERY);
               ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
              user = rs.getString(1);
              schema = rs.getString(2);
              dbName = rs.getString(3);
              dbTime = rs.getString(4);
            }
          }
          long roundTripMs = (System.nanoTime() - rtStart) / 1_000_000L;
          DatabaseMetaData md = c.getMetaData();
          Map<String, Object> sc = new LinkedHashMap<>();
          sc.put("ok", true);
          sc.put("connectLatencyMs", connectMs);
          sc.put("roundTripMs", roundTripMs);
          sc.put("dbProduct", md.getDatabaseProductName());
          sc.put("dbVersion", md.getDatabaseProductVersion());
          sc.put("user", user);
          sc.put("schema", schema);
          sc.put("dbName", dbName);
          sc.put("dbTime", dbTime);
          String text = String.format("""
                    OK — connection verified
                    connectLatencyMs: %d
                    roundTripMs: %d
                    dbProduct: %s
                    dbVersion: %s
                    user: %s
                    schema: %s
                    dbName: %s
                    dbTime: %s
               """, connectMs, roundTripMs, md.getDatabaseProductName(),
                  md.getDatabaseProductVersion(), user, schema, dbName, dbTime
          );
          return McpSchema.CallToolResult.builder()
                  .structuredContent(sc)
                  .addTextContent(text)
                  .build();
        }
      }))
    .build();
  }

  private static McpServerFeatures.SyncToolSpecification getDbSessionContextTool(ServerConfig config) {
    return McpServerFeatures.SyncToolSpecification.builder()
      .tool(McpSchema.Tool.builder()
         .name("db-session-context")
         .title("DB Session Context")
         .description("Returns database session identity, activated DeepSec roles, and provider-specific IAM roles or groups for diagnostics.")
         .inputSchema(jsonSchema(ToolSchemas.NO_INPUT_SCHEMA))
         .build())
      .callHandler((exchange, callReq) -> tryCall(() -> {
        try (Connection c = openConnection(config, null);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("""
                     SELECT
                       SYS_CONTEXT('USERENV', 'SESSION_USER') AS SESSION_USER,
                       SYS_CONTEXT('USERENV', 'CURRENT_USER') AS CURRENT_USER,
                       ORA_END_USER_CONTEXT.username AS END_USER_CONTEXT_USERNAME
                     FROM dual
                     """)) {
          List<Map<String,Object>> rows = rsToList(rs);
          Map<String,Object> payload = rows.isEmpty() ? new LinkedHashMap<>() : rows.get(0);
          payload.put("roles", queryEndUserDataRoles(c));
          AuthenticatedPrincipal principal = EndUserSecurityContextHolder.getAuthenticatedPrincipal();
          if (principal != null && principal.isAzureIssuer()) {
            payload.put("azureRoles", principal.roles());
          } else if (principal != null && principal.isOciIssuer()) {
            payload.put("ociGroups", principal.groups());
          }
          return McpSchema.CallToolResult.builder()
                  .structuredContent(payload)
                  .addTextContent(new ObjectMapper().writeValueAsString(payload))
                  .build();
        }
      }))
    .build();
  }

  private static List<String> queryEndUserDataRoles(Connection connection) throws SQLException {
    List<String> roles = new ArrayList<>();
    try (Statement statement = connection.createStatement();
         ResultSet resultSet = statement.executeQuery(
                 "SELECT role_name FROM v$end_user_data_role ORDER BY role_name")) {
      while (resultSet.next()) {
        roles.add(resultSet.getString(1));
      }
    }
    return roles;
  }

  private static McpServerFeatures.SyncToolSpecification getDbMetricsTool(ServerConfig config) {
    return McpServerFeatures.SyncToolSpecification.builder()
      .tool(McpSchema.Tool.builder()
         .name("db-metrics-range")
         .title("DB Metrics")
         .description("Returns Oracle DB metrics from V$SYSSTAT (cumulative counters only).")
         .inputSchema(jsonSchema(ToolSchemas.NO_INPUT_SCHEMA))
         .build())
      .callHandler((exchange, callReq) -> tryCall(() -> {
        try (Connection c = openConnection(config, null);
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(SqlQueries.DB_METRICS_RANGE)) {
          var rows = rsToList(rs);
          Map<String, Object> metrics = new LinkedHashMap<>();
          StringBuilder text = new StringBuilder(
                  "Live metrics — V$SYSSTAT (cumulative counters; rates not available):\n"
          );
          for (Map<String, Object> r : rows) {
            String name = String.valueOf(r.get("NAME"));
            Object value = r.get("VALUE");
            metrics.put(name, Map.of("value", value, "unit", ""));
            text.append("- ").append(name).append(": ").append(value).append("\n");
          }
          return McpSchema.CallToolResult.builder()
                  .structuredContent(Map.of(
                          "source", "V$SYSSTAT",
                          "note", "Cumulative since instance startup; these are totals, not per-second rates.",
                          "metrics", metrics))
                  .addTextContent(text.toString().trim())
                  .build();
        }
      }))
    .build();
  }

  public static McpServerFeatures.SyncToolSpecification getExplainAndExecutePlanTool(ServerConfig config) {
    return McpServerFeatures.SyncToolSpecification.builder()
      .tool(McpSchema.Tool.builder()
         .name("explain-plan")
         .title("Explain Plan (static or dynamic)")
         .description("""
            Returns an Oracle execution plan for the provided SQL.
            Static mode uses EXPLAIN PLAN without running the target statement.
            Dynamic mode executes the supplied SELECT. Obtain explicit user approval first.
            A SELECT can invoke functions with side effects, acquire locks, or consume significant resources.
            Use static mode for other supported statements or when execution is not approved.
            Returns planText (DBMS_XPLAN output).
            
            You are an Oracle SQL performance expert. Explain the execution plan to the user in clear language and then provide prioritized, practical tuning advice.
            
            Instructions:
            1) Summarize how the query executes (major steps, joins, access paths).
            2) Point out potential bottlenecks (scans, sorts, joins, TEMP/PGA, cardinality mismatches if present).
            3) Give the top 3–5 tuning ideas with rationale (indexes, predicates, rewrites, stats/histograms, hints if appropriate).
            4) Mention any trade-offs or risks.
          """)
         .inputSchema(jsonSchema(ToolSchemas.EXPLAIN_PLAN))
         .build())
      .callHandler((exchange, callReq) -> tryCall(() -> {
        var args = callReq.arguments();
        if (!(args.get("sql") instanceof String sql) || sql.isBlank()) {
          return new McpSchema.CallToolResult("Parameter 'sql' is required", true);
        }
        String mode = String.valueOf(args.getOrDefault("mode", "static")).toLowerCase(Locale.ROOT);
        boolean dynamic = "dynamic".equals(mode);
        // Older callers could request a plan without execution. Never silently run their SQL.
        if (dynamic && args.containsKey("execute") && !Boolean.TRUE.equals(args.get("execute"))) {
          return new McpSchema.CallToolResult(
              "Dynamic mode executes the SELECT. Remove 'execute' and use static mode to avoid execution.", true);
        }

        try (Connection c = openConnection(config, null)) {
          Integer maxRows = null;
          try {
            Object mr = args.get("maxRows");
            if (mr != null) maxRows = Integer.parseInt(String.valueOf(mr));
          } catch (Exception ignored) {}
          String xplanOptions = Objects.toString(args.get("xplanOptions"), null);
          String planText = getExplainPlan(c, sql, dynamic, maxRows, xplanOptions);
          return McpSchema.CallToolResult.builder()
              .structuredContent(Map.of("mode", mode, "sql", sql, "planText", planText))
              .addTextContent(planText)
              .build();
        }
      }))
    .build();
  }

  static String getExplainPlan(Connection c, String sql, boolean dynamic, Integer maxRows,
      String xplanOptions) throws SQLException {
    if (!dynamic) {
      try (Statement st = c.createStatement()) {
        st.executeUpdate("EXPLAIN PLAN FOR " + sql);
      }
    } else {
      // Oracle can implicitly commit DDL, so rollback cannot protect arbitrary SQL execution.
      if (!SELECT_VERB.matcher(sql.stripLeading()).find()) {
        throw new SQLException("Dynamic explain plans require SQL starting with SELECT. Use static mode for other statements.");
      }
      try (PreparedStatement ps = c.prepareStatement(sql)) {
        ps.setMaxRows((maxRows != null && maxRows > 0) ? maxRows : 1);
        ps.setFetchSize(1);
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
        }
      }
    }
    return readXplan(c, dynamic, xplanOptions);
  }

  /** Read DBMS_XPLAN for either EXPLAIN PLAN or last cursor. */
  private static String readXplan(Connection c, boolean dynamic, String xplanOptions) throws SQLException {
    final String opts = (xplanOptions == null || xplanOptions.isBlank())
            ? (dynamic ? "ALLSTATS LAST +PEEKED_BINDS +OUTLINE +PROJECTION"
            : "BASIC +OUTLINE +PROJECTION +ALIAS")
            : xplanOptions;
    final String q = dynamic
            ? "SELECT PLAN_TABLE_OUTPUT FROM TABLE(DBMS_XPLAN.DISPLAY_CURSOR(NULL, NULL, ?))"
            : "SELECT PLAN_TABLE_OUTPUT FROM TABLE(DBMS_XPLAN.DISPLAY(NULL, NULL, ?))";

    StringBuilder sb = new StringBuilder();
    try (PreparedStatement ps = c.prepareStatement(q)) {
      ps.setString(1, opts);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) sb.append(Objects.toString(rs.getString(1), "")).append('\n');
      }
    }
    return sb.toString().trim();
  }

  private static int execUpdate(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement()) {
      return st.executeUpdate(sql);
    }
  }

  private static class ConnLease implements AutoCloseable {
    final Connection c;
    final boolean closeOnExit;
    final AutoCloseable release;

    ConnLease(Connection c, boolean closeOnExit) {
      this(c, closeOnExit, null);
    }

    ConnLease(Connection c, boolean closeOnExit, AutoCloseable release) {
      this.c = c;
      this.closeOnExit = closeOnExit;
      this.release = release;
    }

    @Override
    public void close() {
      if (closeOnExit) {
        try { c.close(); } catch (Exception ignored) {}
      }
      if (release != null) {
        try { release.close(); } catch (Exception ignored) {}
      }
    }
  }

  private static DatabaseOperatorTools.ConnLease acquireConnection(ServerConfig config,
                                               Object txIdArg) throws SQLException {
    String txId = (txIdArg == null) ? null : String.valueOf(txIdArg);
    if (txId == null || txId.isBlank()) {
      Connection c = openConnection(config, null);
      try {
        c.setAutoCommit(true);
      } catch (Exception ignored) {}
      return new DatabaseOperatorTools.ConnLease(c, true);
    }
    OwnedTransactionRegistry.Lease lease = TX.acquire(currentTransactionOwner(), txId);
    return new DatabaseOperatorTools.ConnLease(lease.connection(), false, lease);
  }

  private static String currentTransactionOwner() throws SQLException {
    AuthenticatedPrincipal principal = EndUserSecurityContextHolder.getAuthenticatedPrincipal();
    if (principal != null) {
      return principal.ownerId();
    }
    if (LoadedConstants.AUTH_ENABLED) {
      throw new SQLException("Authenticated transaction owner is unavailable");
    }
    return "unauthenticated";
  }

}
