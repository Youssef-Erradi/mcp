/*
 ** Oracle Database MCP Toolkit version 1.0.0
 **
 ** Copyright (c) 2026 Oracle and/or its affiliates.
 ** Licensed under the Universal Permissive License v 1.0 as shown at https://oss.oracle.com/licenses/upl/
 */

package com.oracle.database.mcptoolkit.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.modelcontextprotocol.spec.McpSchema;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DatabaseOperatorToolsTest {
  @ParameterizedTest
  @ValueSource(strings = {
      "CREATE TABLE plan_test (id NUMBER)",
      "UPDATE plan_test SET id = 1",
      "BEGIN NULL; END;",
      "COMMIT",
      "SELECTED"
  })
  void dynamicPlanRejectsNonSelectBeforeUsingJdbc(String sql) {
    Connection connection = jdbc(Connection.class, (proxy, method, args) -> {
      throw new AssertionError("Unexpected JDBC call: " + method.getName());
    });

    SQLException error = assertThrows(SQLException.class,
        () -> DatabaseOperatorTools.getExplainPlan(connection, sql, true, null, null));
    assertEquals("Dynamic explain plans require SQL starting with SELECT. Use static mode for other statements.",
        error.getMessage());
  }

  @Test
  void dynamicPlanRejectsLegacyOptOutBeforeConnecting() {
    var tool = DatabaseOperatorTools.getExplainAndExecutePlanTool(null);
    var request = new McpSchema.CallToolRequest("explain-plan",
        Map.of("sql", "SELECT 1 FROM dual", "mode", "dynamic", "execute", false));

    var result = tool.callHandler().apply(null, request);

    assertEquals(true, result.isError());
    assertEquals("Dynamic mode executes the SELECT. Remove 'execute' and use static mode to avoid execution.",
        ((McpSchema.TextContent) result.content().get(0)).text());
  }

  @Test
  void dynamicPlanExecutesSelectAndBindsFormat() throws Exception {
    String sql = "  select 1 from dual";
    String format = "ALLSTATS LAST";
    String display = "SELECT PLAN_TABLE_OUTPUT FROM TABLE(DBMS_XPLAN.DISPLAY_CURSOR(NULL, NULL, ?))";
    List<String> calls = new ArrayList<>();
    Connection connection = jdbc(Connection.class, (proxy, method, args) -> {
      assertEquals("prepareStatement", method.getName());
      String preparedSql = (String) args[0];
      calls.add(preparedSql);
      return jdbc(PreparedStatement.class, (statement, operation, values) -> switch (operation.getName()) {
        case "setMaxRows", "setFetchSize" -> {
          assertEquals(sql, preparedSql);
          assertEquals(1, values[0]);
          yield null;
        }
        case "setString" -> {
          assertEquals(display, preparedSql);
          assertEquals(List.of(1, format), List.of(values));
          calls.add("bind format");
          yield null;
        }
        case "executeQuery" -> {
          calls.add("execute " + preparedSql);
          yield emptyRows();
        }
        case "close" -> null;
        default -> throw new AssertionError(operation.getName());
      });
    });

    DatabaseOperatorTools.getExplainPlan(connection, sql, true, null, format);

    assertEquals(List.of(sql, "execute " + sql, display, "bind format", "execute " + display), calls);
  }

  @Test
  void staticPlanWrapsDmlInExplainPlan() throws Exception {
    String sql = "UPDATE plan_test SET id = 1";
    List<String> executed = new ArrayList<>();
    Connection connection = jdbc(Connection.class, (proxy, method, args) -> switch (method.getName()) {
      case "createStatement" -> jdbc(Statement.class, (statement, operation, values) -> switch (operation.getName()) {
        case "executeUpdate" -> {
          executed.add((String) values[0]);
          yield 1;
        }
        case "close" -> null;
        default -> throw new AssertionError(operation.getName());
      });
      case "prepareStatement" -> {
        assertEquals("SELECT PLAN_TABLE_OUTPUT FROM TABLE(DBMS_XPLAN.DISPLAY(NULL, NULL, ?))", args[0]);
        yield jdbc(PreparedStatement.class, (statement, operation, values) -> switch (operation.getName()) {
          case "setString", "close" -> null;
          case "executeQuery" -> emptyRows();
          default -> throw new AssertionError(operation.getName());
        });
      }
      default -> throw new AssertionError(method.getName());
    });

    DatabaseOperatorTools.getExplainPlan(connection, sql, false, null, null);

    assertEquals(List.of("EXPLAIN PLAN FOR " + sql), executed);
  }

  private static ResultSet emptyRows() {
    return jdbc(ResultSet.class, (proxy, method, args) -> switch (method.getName()) {
      case "next" -> false;
      case "close" -> null;
      default -> throw new AssertionError(method.getName());
    });
  }

  private static <T> T jdbc(Class<T> type, InvocationHandler handler) {
    return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
  }
}
