package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import net.sf.jsqlparser.expression.Alias;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.CaseExpression;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.WhenClause;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Division;
import net.sf.jsqlparser.expression.operators.arithmetic.Multiplication;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.expression.operators.relational.CosineSimilarity;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.GreaterThan;
import net.sf.jsqlparser.expression.operators.relational.GreaterThanEquals;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsDistinctExpression;
import net.sf.jsqlparser.expression.operators.relational.MinorThan;
import net.sf.jsqlparser.expression.operators.relational.MinorThanEquals;
import net.sf.jsqlparser.expression.operators.relational.NotEqualsTo;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.create.table.ColumnDefinition;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.ParenthesedFromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.WithItem;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.statement.update.UpdateSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * B223 / B265 机器检查：IB 相关的编号有两种"id 空间"，不能互相比较。
 * <ul>
 *   <li>客户 id（{@link Sp#CUST}）：{@code customer.id}、{@code customer.parent_ib_id}（上级 IB 的<b>客户 id</b>）、各表的 {@code customer_id}；</li>
 *   <li>IB 节点 id（{@link Sp#NODE}）：{@code ib_node.id}、{@code ib_node.parent_ib_id}、{@code ib_application.parent_ib_id / inviter_ib_id / ib_id}、
 *       {@code ib_move_order.ib_id / old_parent_ib_id / new_parent_ib_id}、{@code ib_parent_log.ib_id / parent_ib_id}、各表的 {@code *ib_id}。</li>
 * </ul>
 * 按列登记在 {@link #REG}；{@link #登记齐全} 用 JSqlParser 读迁移里的建表语句，名字以 {@code ib_id} / {@code customer_id} 结尾的列都必须登记。
 *
 * <p>怎么查（JSqlParser 解析，不用正则读 Java，见 {@link ParserFirstTest}）：每个子查询各有一层别名作用域（内层同名别名遮住外层，关联子查询往外找）；
 * CTE 和派生表的输出列按位置 / 别名带上 id 空间（含列改名 {@code WITH p(pid) AS …}、{@code AS d(pid)}）；表达式的 id 空间穿过
 * CAST、算术（{@code +0}）、函数参数（COALESCE 等）、CASE、标量子查询。比较 {@code = <> != < > <= >= <=> IS DISTINCT FROM}、
 * {@code IN (列表)}、{@code IN (子查询)}、行构造 {@code (a, b) = (c, d)} / {@code (a, b) IN (SELECT …)} 两边空间不同就报。
 *
 * <p>拦不了（{@link #拦不了的写法记在这里}）：
 * <ol>
 *   <li>分两句查：先把 parent_ib_id 读进 Java，再拿它去 {@code WHERE n.id = ?}——值在 Java 里流过，SQL 里看不到（B223 档案原来就是这样错的；靠行为用例
 *       {@code CustomerParentIbScopeTest}）；</li>
 *   <li>解析不了的片段（拼接断开处、方言写法），登记在 {@link #SKIP}，只许减不许加；</li>
 *   <li>动态表名 / 列名（字符串拼出来的标识符）；不带表名前缀、又在多个来源里都有的列（认不出属于谁就不报）；</li>
 *   <li>没登记的列（{@link #登记齐全} 只认名字以 ib_id / customer_id 结尾的，别的名字存 id 的列要手动登记）；存储过程、视图、触发器里的 SQL。</li>
 * </ol>
 */
class ParentIbIdSpaceTest {
  enum Sp { CUST, NODE }

  /** 列 → id 空间（表名.列名，小写） */
  static final Map<String, Sp> REG = new HashMap<>();

  static {
    for (String c : List.of("customer.id", "customer.parent_ib_id", "staff.linked_customer_id", "ib_node.customer_id", "ib_application.customer_id",
        "ib_application.open_customer_id", "settlement.customer_id", "mt_account.customer_id", "customer_agreement.customer_id",
        "customer_session.customer_id", "customer_login_log.customer_id", "sales_assignment_log.customer_id", "wallet.customer_id",
        "customer_notice.customer_id", "kyc_application.customer_id", "mt_open_order.customer_id", "mt_leverage_order.customer_id",
        "customer_tag_link.customer_id", "customer_follow_up.customer_id", "deposit_address.customer_id", "fund_tx.customer_id",
        "provider_callback.customer_id", "perf_event.customer_id", "recon_diff.customer_id", "restriction.customer_id", "customer_note.customer_id", "withdraw_address_block.customer_id")) {
      REG.put(c, Sp.CUST);
    }
    for (String c : List.of("ib_node.id", "ib_node.parent_ib_id", "ib_application.parent_ib_id", "ib_application.inviter_ib_id", "ib_application.ib_id",
        "ib_move_order.ib_id", "ib_move_order.old_parent_ib_id", "ib_move_order.new_parent_ib_id", "ib_parent_log.ib_id", "ib_parent_log.parent_ib_id",
        "promo_link.ib_id", "ib_account_owner.ib_id", "ib_owner_request.ib_id", "chain_quota_version.bottom_ib_id",
        "chain_quota_version.pending_bottom_ib_id", "chain_quota_member.ib_id", "chain_quota.ib_id", "ib_plan_binding.ib_id", "review_scope.ib_id",
        "commission_item.ib_id", "commission_agg_daily.ib_id", "account_attr_log.ib_id", "settlement.ib_id")) {
      REG.put(c, Sp.NODE);
    }
  }

  /**
   * 解析不了、又提到 parent_ib_id 的 SQL 片段（文件 + 规范化后的整段文字）。<b>只许减不许加</b>：新出现的解析不了的片段让检查失败；
   * 这里登记的片段在源码里没了（改成解析得了 / 删了），也失败，提醒把这一行删掉。
   */
  static final Set<String> SKIP = Set.of(
      "ib/internal/IbListService.java｜WHERE n.parent_ib_id = ?",
      "ib/internal/IbListService.java｜WHERE c.parent_ib_id = ? AND NOT EXISTS (SELECT 1 FROM ib_node k WHERE k.customer_id = c.id)",
      "ib/internal/IbTreeRepo.java｜) UNION ALL SELECT p.id, p.parent_ib_id FROM ib_node p JOIN up ON p.id = up.parent_ib_id)",
      "ib/internal/IbTreeRepo.java｜WITH RECURSIVE up (id, parent_ib_id) AS (SELECT s.id, s.parent_ib_id FROM ib_node s WHERE s.id IN (",
      "ib/internal/IbTreeRepo.java｜WITH RECURSIVE up (id, parent_ib_id) AS (SELECT s.id, s.parent_ib_id FROM ib_node s WHERE s.id IN ( ?",
      "ib/internal/IbTreeRepo.java｜) UNION ALL SELECT c.id FROM ib_node c JOIN down ON c.parent_ib_id = down.id)",
      "ib/internal/IbTreeRepo.java｜) UNION ALL SELECT p.id, p.parent_ib_id FROM ib_node p JOIN up ON p.id = up.parent_ib_id) SELECT DISTINCT t.id FROM up u"
          + " STRAIGHT_JOIN ib_node t ON t.id = u.id WHERE u.parent_ib_id IS NULL ORDER BY t.id FOR UPDATE OF t",
      "ib/internal/IbTreeRepo.java｜) UNION ALL SELECT p.id, p.parent_ib_id FROM ib_node p JOIN up ON p.id = up.parent_ib_id), down (id) AS (SELECT d.id"
          + " FROM ib_node d WHERE d.id IN ( ?",
      "ib/internal/IbTreeRepo.java｜) UNION ALL SELECT c.id FROM ib_node c JOIN down ON c.parent_ib_id = down.id), every (id) AS (SELECT u.id FROM up u"
          + " UNION SELECT w.id FROM down w) SELECT n.id, n.parent_ib_id FROM every e STRAIGHT_JOIN ib_node n ON n.id = e.id ORDER BY n.id FOR SHARE OF n");

  // ------------------------------------------------------------------ 解析

  /** 拼进来的变量（{@link LockingReadTest#sqls} 记成 ?）不在值的位置上时（例如拼进来的整段 WHERE）去掉，好让解析器解析 */
  static final Set<String> VALUE_BEFORE = Set.of("=", "<", ">", "<=", ">=", "<>", "!=", "<=>", "(", ",", "IN", "LIMIT", "OFFSET", "AND", "OR", "LIKE",
      "BY", "THEN", "ELSE", "WHEN", "+", "-", "*", "/", "SET", "VALUES", "SELECT", "NOT", "IS", "BETWEEN", "INTERVAL");

  static String dropStrayMarks(String sql) {
    List<String> out = new ArrayList<>();
    for (String tok : sql.split(" ")) {
      if (tok.isEmpty()) continue;
      String prev = out.isEmpty() ? "" : out.get(out.size() - 1);
      boolean valueSpot = VALUE_BEFORE.contains(prev.toUpperCase()) || prev.endsWith("(") || prev.endsWith(",");
      if (tok.equals("?") && !valueSpot) continue;
      out.add(tok);
    }
    return String.join(" ", out);
  }

  /** 在方法调用处断开的片段（例如 {@code IN ( ?} 后面是 marks(n)）补上缺的右括号 */
  static String closeParens(String sql) {
    int open = 0;
    for (char ch : sql.toCharArray()) open += ch == '(' ? 1 : ch == ')' ? -1 : 0;
    return open > 0 ? sql + " )".repeat(open) : sql;
  }

  static Statement parse(String sql) {
    for (String q : List.of(sql, dropStrayMarks(sql), closeParens(dropStrayMarks(sql)))) {
      try {
        return CCJSqlParserUtil.parse(q);
      } catch (Exception e) {
        // 再试下一种修补
      }
    }
    return null;
  }

  /** 看起来是 SQL（不是单独一个列名，例如 rs.getObject("parent_ib_id")） */
  static boolean sqlish(String q) {
    String u = " " + q.toUpperCase() + " ";
    for (String k : List.of(" SELECT ", " FROM ", " JOIN ", " WHERE ", " UPDATE ", " INSERT ", " DELETE ", " WITH ", " SET ", " ON ")) {
      if (u.contains(k)) return true;
    }
    return false;
  }

  // ------------------------------------------------------------------ 作用域和 id 空间

  /** 一层别名作用域：别名 → 这个来源的列 → id 空间；parent = 外层（关联子查询往外找） */
  static final class Scope {
    final Scope parent;
    final Map<String, Map<String, Sp>> sources = new LinkedHashMap<>();
    final Map<String, Map<String, Sp>> ctes;

    Scope(Scope parent, Map<String, Map<String, Sp>> ctes) {
      this.parent = parent;
      this.ctes = ctes;
    }

    Map<String, Sp> cte(String name) {
      for (Scope s = this; s != null; s = s.parent) {
        if (s.ctes.containsKey(name)) return s.ctes.get(name);
      }
      return null;
    }
  }

  static String norm(String name) {
    return name == null ? null : name.replace("`", "").replace("\"", "").toLowerCase();
  }

  static Map<String, Sp> tableCols(String table) {
    Map<String, Sp> m = new LinkedHashMap<>();
    String prefix = table + ".";
    REG.forEach((k, v) -> {
      if (k.startsWith(prefix)) m.put(k.substring(prefix.length()), v);
    });
    return m;
  }

  /** 一次检查：收集报出来的问题 */
  static final class Checker {
    final List<String> out = new ArrayList<>();

    /** 一条语句 */
    void statement(Statement st) {
      Scope root = new Scope(null, new HashMap<>());
      if (st instanceof Select s) {
        select(s, root);
      } else if (st instanceof Update u) {
        Scope sc = new Scope(root, withs(u.getWithItemsList(), root));
        addFrom(sc, u.getTable());
        if (u.getFromItem() != null) addFrom(sc, u.getFromItem());
        joins(sc, u.getStartJoins());
        joins(sc, u.getJoins());
        if (u.getUpdateSets() != null) {
          for (UpdateSet set : u.getUpdateSets()) {
            ExpressionList<?> cols = set.getColumns();
            ExpressionList<?> vals = set.getValues();
            for (int i = 0; cols != null && vals != null && i < cols.size() && i < vals.size(); i++) {
              compare(cols.get(i), vals.get(i), sc, "UPDATE SET");
              expr(vals.get(i), sc);
            }
          }
        }
        expr(u.getWhere(), sc);
      } else if (st instanceof Delete d) {
        Scope sc = new Scope(root, withs(d.getWithItemsList(), root));
        addFrom(sc, d.getTable());
        if (d.getUsingList() != null) for (Table t : d.getUsingList()) addFrom(sc, t);
        joins(sc, d.getJoins());
        expr(d.getWhere(), sc);
      } else if (st instanceof Insert ins) {
        if (ins.getSelect() != null) {
          List<Map.Entry<String, Sp>> outCols = select(ins.getSelect(), root);
          ExpressionList<Column> cols = ins.getColumns();
          String table = norm(ins.getTable().getName());
          for (int i = 0; cols != null && i < cols.size() && i < outCols.size(); i++) {
            Sp target = REG.get(table + "." + norm(cols.get(i).getColumnName()));
            Sp src = outCols.get(i).getValue();
            if (target != null && src != null && target != src) out.add("INSERT 的列 " + table + "." + cols.get(i).getColumnName() + " 是 " + target + "，值是 " + src);
          }
        }
      }
    }

    Map<String, Map<String, Sp>> withs(List<WithItem<?>> items, Scope outer) {
      Map<String, Map<String, Sp>> ctes = new HashMap<>();
      if (items == null) return ctes;
      Scope sc = new Scope(outer, ctes);
      for (WithItem<?> w : items) {
        // 递归 CTE 先按列名占位，自己引用自己时认得出（空间按第一遍算出来的再补）
        String name = norm(w.getUnquotedAliasName() == null ? w.getAliasName() : w.getUnquotedAliasName());
        List<String> renamed = new ArrayList<>();
        if (w.getWithItemList() != null) for (SelectItem<?> si : w.getWithItemList()) renamed.add(norm(si.toString()));
        ctes.put(name, new LinkedHashMap<>());
        if (w.getSelect() == null) continue;
        List<Map.Entry<String, Sp>> cols = select(w.getSelect(), sc);
        Map<String, Sp> m = new LinkedHashMap<>();
        for (int i = 0; i < cols.size(); i++) {
          String col = i < renamed.size() ? renamed.get(i) : cols.get(i).getKey();
          if (col != null) m.put(col, cols.get(i).getValue());
        }
        ctes.put(name, m);
        // 再算一遍（递归部分用上第一遍的空间）
        List<Map.Entry<String, Sp>> again = select(w.getSelect(), sc);
        for (int i = 0; i < again.size(); i++) {
          String col = i < renamed.size() ? renamed.get(i) : again.get(i).getKey();
          if (col != null && m.get(col) == null) m.put(col, again.get(i).getValue());
        }
      }
      return ctes;
    }

    /** 一个 SELECT：返回输出列（名字 → id 空间，按位置） */
    List<Map.Entry<String, Sp>> select(Select s, Scope outer) {
      if (s == null) return List.of();
      Scope withScope = outer;
      if (s.getWithItemsList() != null && !s.getWithItemsList().isEmpty()) withScope = new Scope(outer, withs(s.getWithItemsList(), outer));
      if (s instanceof ParenthesedSelect p) return select(p.getSelect(), withScope);
      if (s instanceof SetOperationList u) {
        List<Map.Entry<String, Sp>> first = null;
        for (Select part : u.getSelects()) {
          List<Map.Entry<String, Sp>> cols = select(part, withScope);
          if (first == null) {
            first = new ArrayList<>(cols);
          } else {
            for (int i = 0; i < first.size() && i < cols.size(); i++) {
              if (first.get(i).getValue() == null && cols.get(i).getValue() != null) first.set(i, new AbstractMap.SimpleEntry<>(first.get(i).getKey(), cols.get(i).getValue()));
            }
          }
        }
        return first == null ? List.of() : first;
      }
      if (!(s instanceof PlainSelect p)) return List.of();
      Scope sc = new Scope(withScope, new HashMap<>());
      if (p.getFromItem() != null) addFrom(sc, p.getFromItem());
      joins(sc, p.getJoins());
      expr(p.getWhere(), sc);
      expr(p.getHaving(), sc);
      List<Map.Entry<String, Sp>> outCols = new ArrayList<>();
      for (SelectItem<?> si : p.getSelectItems()) {
        Expression e = si.getExpression();
        if (e instanceof AllTableColumns atc) {
          Map<String, Sp> m = source(sc, norm(atc.getTable().getName()));
          if (m != null) m.forEach((k, v) -> outCols.add(new AbstractMap.SimpleEntry<>(k, v)));
          continue;
        }
        if (e instanceof AllColumns) {
          for (Map<String, Sp> m : sc.sources.values()) m.forEach((k, v) -> outCols.add(new AbstractMap.SimpleEntry<>(k, v)));
          continue;
        }
        expr(e, sc);
        String name = si.getAlias() != null ? norm(si.getAlias().getName()) : e instanceof Column c ? norm(c.getColumnName()) : "";
        Sp sp = spaceOf(e, sc);
        outCols.add(new AbstractMap.SimpleEntry<>(key(name), sp));
      }
      return outCols;
    }

    static String key(String k) {
      return k == null ? "" : k;
    }

    void joins(Scope sc, List<Join> joins) {
      if (joins == null) return;
      for (Join j : joins) addFrom(sc, j.getRightItem());
      for (Join j : joins) {
        if (j.getOnExpressions() != null) for (Expression on : j.getOnExpressions()) expr(on, sc);
      }
    }

    void addFrom(Scope sc, FromItem f) {
      if (f == null) return;
      Alias a = f.getAlias();
      if (f instanceof Table t) {
        String name = norm(t.getName());
        Map<String, Sp> cols = sc.cte(name);
        if (cols == null) cols = tableCols(name);
        sc.sources.put(a == null ? name : norm(a.getName()), rename(cols, a));
      } else if (f instanceof ParenthesedSelect ps) {
        // 派生表：不能引用同一层的别名，只能看外层
        List<Map.Entry<String, Sp>> cols = select(ps.getSelect(), sc.parent);
        Map<String, Sp> m = new LinkedHashMap<>();
        for (Map.Entry<String, Sp> c : cols) m.put(c.getKey(), c.getValue());
        sc.sources.put(a == null ? "" : norm(a.getName()), rename(m, a));
      } else if (f instanceof ParenthesedFromItem pf) {
        addFrom(sc, pf.getFromItem());
        joins(sc, pf.getJoins());
      }
    }

    /** {@code AS d(pid, x)}：按位置改名 */
    static Map<String, Sp> rename(Map<String, Sp> cols, Alias a) {
      if (a == null || a.getAliasColumns() == null || a.getAliasColumns().isEmpty()) return cols;
      List<Sp> vals = new ArrayList<>(cols.values());
      Map<String, Sp> m = new LinkedHashMap<>();
      for (int i = 0; i < a.getAliasColumns().size(); i++) m.put(norm(a.getAliasColumns().get(i).name), i < vals.size() ? vals.get(i) : null);
      return m;
    }

    static Map<String, Sp> source(Scope sc, String alias) {
      for (Scope s = sc; s != null; s = s.parent) {
        if (s.sources.containsKey(alias)) return s.sources.get(alias);
      }
      return null;
    }

    /** 列的 id 空间：带前缀的按作用域从里往外找别名；不带前缀的在最近一层里找，只有一个来源有这一列才算 */
    static Sp column(Column c, Scope sc) {
      String col = norm(c.getColumnName());
      if (c.getTable() != null && c.getTable().getName() != null) {
        Map<String, Sp> m = source(sc, norm(c.getTable().getName()));
        return m == null ? null : m.get(col);
      }
      for (Scope s = sc; s != null; s = s.parent) {
        List<Sp> hits = new ArrayList<>();
        boolean any = false;
        for (Map<String, Sp> m : s.sources.values()) {
          if (m.containsKey(col)) {
            any = true;
            hits.add(m.get(col));
          }
        }
        if (any) return hits.size() == 1 ? hits.get(0) : null;
      }
      return null;
    }

    /** 表达式的 id 空间（不是编号返回 null） */
    Sp spaceOf(Expression e, Scope sc) {
      if (e == null) return null;
      if (e instanceof Column c) return column(c, sc);
      if (e instanceof CastExpression c) return spaceOf(c.getLeftExpression(), sc);
      if (e instanceof SignedExpression s) return spaceOf(s.getExpression(), sc);
      if (e instanceof Addition || e instanceof Subtraction || e instanceof Multiplication || e instanceof Division) {
        BinaryExpression b = (BinaryExpression) e;
        Sp l = spaceOf(b.getLeftExpression(), sc);
        return l != null ? l : spaceOf(b.getRightExpression(), sc);
      }
      if (e instanceof Function f) {
        String n = f.getName() == null ? "" : f.getName().toUpperCase();
        if (n.equals("COUNT") || f.getParameters() == null) return null;
        for (Expression x : f.getParameters()) {
          Sp s = spaceOf(x, sc);
          if (s != null) return s;
        }
        return null;
      }
      if (e instanceof CaseExpression c) {
        for (WhenClause w : c.getWhenClauses()) {
          Sp s = spaceOf(w.getThenExpression(), sc);
          if (s != null) return s;
        }
        return spaceOf(c.getElseExpression(), sc);
      }
      if (e instanceof ParenthesedSelect ps) {
        List<Map.Entry<String, Sp>> cols = select(ps.getSelect(), sc);
        return cols.isEmpty() ? null : cols.get(0).getValue();
      }
      if (e instanceof ExpressionList<?> l && l.size() == 1) return spaceOf(l.get(0), sc);
      return null;
    }

    /** 两边比较：行构造按位置比，其余比 id 空间 */
    void compare(Expression a, Expression b, Scope sc, String op) {
      if (a instanceof ExpressionList<?> la && la.size() > 1) {
        if (b instanceof ExpressionList<?> lb && lb.size() == la.size()) {
          for (int i = 0; i < la.size(); i++) compare(la.get(i), lb.get(i), sc, op);
          return;
        }
        if (b instanceof ParenthesedSelect ps) {
          List<Map.Entry<String, Sp>> cols = select(ps.getSelect(), sc);
          for (int i = 0; i < la.size() && i < cols.size(); i++) report(spaceOf(la.get(i), sc), cols.get(i).getValue(), la.get(i) + " " + op + " 子查询第 " + (i + 1) + " 列");
          return;
        }
      }
      report(spaceOf(a, sc), spaceOf(b, sc), a + " " + op + " " + b);
    }

    void report(Sp x, Sp y, String what) {
      if (x != null && y != null && x != y) out.add(x + " 和 " + y + " 比较（客户 id 和 ib_node.id 不是同一种编号）：" + what);
    }

    /** 走一遍表达式：遇到比较就核对；遇到子查询开一层新的作用域 */
    void expr(Expression e, Scope sc) {
      if (e == null) return;
      Checker self = this;
      e.accept(new ExpressionVisitorAdapter<Void>() {
        private <S> void cmp(BinaryExpression b, String op, S context) {
          compare(b.getLeftExpression(), b.getRightExpression(), sc, op);
          b.getLeftExpression().accept(this, context);
          b.getRightExpression().accept(this, context);
        }

        @Override
        public <S> Void visit(EqualsTo x, S context) {
          cmp(x, "=", context);
          return null;
        }

        @Override
        public <S> Void visit(NotEqualsTo x, S context) {
          cmp(x, "<>", context);
          return null;
        }

        @Override
        public <S> Void visit(GreaterThan x, S context) {
          cmp(x, ">", context);
          return null;
        }

        @Override
        public <S> Void visit(GreaterThanEquals x, S context) {
          cmp(x, ">=", context);
          return null;
        }

        @Override
        public <S> Void visit(MinorThan x, S context) {
          cmp(x, "<", context);
          return null;
        }

        @Override
        public <S> Void visit(MinorThanEquals x, S context) {
          cmp(x, "<=", context);
          return null;
        }

        /** MySQL 的 {@code <=>}（NULL 安全等于）JSqlParser 5.3 解析成 CosineSimilarity */
        @Override
        public <S> Void visit(CosineSimilarity x, S context) {
          cmp(x, "<=>", context);
          return null;
        }

        @Override
        public <S> Void visit(IsDistinctExpression x, S context) {
          cmp(x, "IS DISTINCT FROM", context);
          return null;
        }

        @Override
        public <S> Void visit(InExpression x, S context) {
          Expression r = x.getRightExpression();
          if (r == null) return null;
          if (r instanceof ParenthesedSelect ps) {
            compare(x.getLeftExpression(), ps, sc, "IN");
          } else if (r instanceof ExpressionList<?> l) {
            for (Expression item : l) compare(x.getLeftExpression(), item, sc, "IN");
          } else {
            compare(x.getLeftExpression(), r, sc, "IN");
          }
          x.getLeftExpression().accept(this, context);
          r.accept(this, context);
          return null;
        }

        @Override
        public <S> Void visit(ParenthesedSelect s, S context) {
          self.select(s.getSelect(), sc);
          return null;
        }

        @Override
        public <S> Void visit(Select s, S context) {
          self.select(s, sc);
          return null;
        }
      });
    }
  }

  /** 一段 SQL 里比错的地方（没有返回空）；解析不了返回 null */
  static List<String> problems(String sql) {
    Statement st = parse(sql);
    if (st == null) return null;
    Checker c = new Checker();
    c.statement(st);
    return c.out;
  }

  // ------------------------------------------------------------------ 用例

  @Test
  @DisplayName("B223 / B265：crm-app 里没有拿客户 id 和 ib_node.id 互相比较的 SQL；解析不了又提到 parent_ib_id 的片段只能是登记过的（只减不增）")
  void parentIbId不串() throws IOException {
    Path root = Path.of("src/main/java/app/crm");
    List<String> bad = new ArrayList<>();
    Set<String> unparsed = new TreeSet<>();
    int seen = 0;
    try (Stream<Path> files = Files.walk(root)) {
      for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
        String rel = root.relativize(f).toString().replace('\\', '/');
        for (LockingReadTest.Sql s : LockingReadTest.sqls(Files.readString(f))) {
          String q = String.join(" ", s.text().split("\\s+")).strip();
          if (!q.toLowerCase().contains("ib_id") && !q.toLowerCase().contains("customer_id")) continue;
          if (!sqlish(q)) continue;
          List<String> ps = problems(q);
          if (ps == null) {
            if (q.toLowerCase().contains("parent_ib_id")) unparsed.add(rel + "｜" + q);
            continue;
          }
          seen++;
          for (String p : ps) bad.add(rel + " 第 " + s.line() + " 行：" + p);
        }
      }
    }
    assertThat(seen).as("解析到了现有用 ib_id / customer_id 的 SQL（路径没写错、解析器没全失败）").isGreaterThanOrEqualTo(100);
    assertThat(bad).isEmpty();
    assertThat(new TreeSet<>(unparsed)).as("新出现解析不了的片段（改成解析得了的写法；实在不行登记进 SKIP 要人看）").isSubsetOf(SKIP);
    assertThat(new TreeSet<>(SKIP)).as("SKIP 只减不增：源码里已经没有的片段从名单里删掉").isSubsetOf(unparsed);
  }

  @Test
  @DisplayName("B265 登记齐全：迁移里名字以 ib_id / customer_id 结尾的列都登记了 id 空间")
  void 登记齐全() throws IOException {
    Path dir = Path.of("src/main/resources/db/migration");
    Map<String, String> missing = new TreeMap<>();
    int tables = 0;
    try (Stream<Path> files = Files.list(dir)) {
      for (Path f : files.filter(x -> x.getFileName().toString().endsWith(".sql")).sorted().toList()) {
        String text = Files.readString(f);
        for (String piece : text.split(";")) {
          String stmt = piece.strip();
          int at = stmt.toUpperCase().indexOf("CREATE TABLE");
          if (at < 0) continue;
          Statement st;
          try {
            st = CCJSqlParserUtil.parse(stmt.substring(at));
          } catch (Exception e) {
            continue;
          }
          if (!(st instanceof CreateTable ct) || ct.getColumnDefinitions() == null) continue;
          tables++;
          String t = norm(ct.getTable().getName());
          for (ColumnDefinition cd : ct.getColumnDefinitions()) {
            String c = norm(cd.getColumnName());
            if ((c.endsWith("ib_id") || c.endsWith("customer_id")) && !REG.containsKey(t + "." + c)) missing.put(t + "." + c, f.getFileName().toString());
          }
        }
      }
    }
    assertThat(tables).as("解析到了迁移里的建表语句").isGreaterThanOrEqualTo(40);
    assertThat(missing).as("新列要在 REG 里登记它是客户 id 还是 ib_node.id").isEmpty();
  }

  @Test
  @DisplayName("对的写法不报：customer 连 customer、ib_node 连 ib_node、customer_id 连 customer.id、ib_application / ib_move_order 的上级连 ib_node.id")
  void 对的不报() {
    for (String ok : List.of(
        "SELECT pc.name FROM customer c LEFT JOIN customer pc ON pc.id = c.parent_ib_id",
        "SELECT 1 FROM ib_node n LEFT JOIN ib_node pn ON pn.id = n.parent_ib_id LEFT JOIN customer pc ON pc.id = pn.customer_id",
        "SELECT 1 FROM customer d JOIN ib_node n ON d.parent_ib_id = n.customer_id",
        "SELECT 1 FROM ib_application x LEFT JOIN ib_node pn ON pn.id = x.parent_ib_id ? ? ORDER BY x.id LIMIT ?",
        "SELECT 1 FROM ib_move_order x JOIN ib_node o ON o.id = x.old_parent_ib_id JOIN ib_node nn ON nn.id = x.new_parent_ib_id",
        "SELECT 1 FROM ib_parent_log l JOIN ib_node n ON n.id = l.parent_ib_id",
        "WITH RECURSIVE up (id, parent_ib_id) AS (SELECT s.id, s.parent_ib_id FROM ib_node s WHERE s.id = ? UNION ALL SELECT p.id, p.parent_ib_id"
            + " FROM ib_node p JOIN up ON p.id = up.parent_ib_id) SELECT u.id FROM up u",
        "SELECT 1 FROM customer c WHERE c.parent_ib_id IN (SELECT n.customer_id FROM ib_node n)",
        "SELECT 1 FROM ib_node n WHERE EXISTS (SELECT 1 FROM customer n WHERE n.parent_ib_id = n.id)")) {
      assertThat(problems(ok)).as(ok).isEmpty();
    }
  }

  @Test
  @DisplayName("绕过：B223 原写法和 #106 审查的绕过方式（IN 子查询、标量子查询、<=>、CAST、+0、函数、行构造、CTE 改名、派生表改名、别名遮蔽、"
      + "ib_application / ib_move_order / ib_parent_log、UPDATE、INSERT … SELECT）都报")
  void 绕过() {
    Map<String, String> cases = new LinkedHashMap<>();
    cases.put("B223 原写法", "SELECT pc.name FROM customer c LEFT JOIN ib_node pn ON pn.id = c.parent_ib_id LEFT JOIN customer pc ON pc.id = pn.customer_id"
        + " ? ORDER BY c.id DESC LIMIT ?");
    cases.put("左右对调", "SELECT 1 FROM customer AS c JOIN ib_node n ON c.parent_ib_id = n.id");
    cases.put("反向：customer.id = ib_node.parent_ib_id", "SELECT 1 FROM ib_node n JOIN customer pc ON pc.id = n.parent_ib_id");
    cases.put("1 IN 子查询", "SELECT 1 FROM customer c WHERE c.parent_ib_id IN (SELECT n.id FROM ib_node n)");
    cases.put("2 标量子查询", "SELECT 1 FROM customer c WHERE (SELECT n.id FROM ib_node n WHERE n.customer_id = c.id) = c.parent_ib_id");
    cases.put("3 <=>", "SELECT 1 FROM customer c JOIN ib_node n ON n.id <=> c.parent_ib_id");
    cases.put("4 CAST", "SELECT 1 FROM customer c JOIN ib_node n ON n.id = CAST(c.parent_ib_id AS UNSIGNED)");
    cases.put("5 +0", "SELECT 1 FROM customer c JOIN ib_node n ON n.id = c.parent_ib_id + 0");
    cases.put("6 函数 COALESCE / IFNULL", "SELECT 1 FROM customer c JOIN ib_node n ON n.id = COALESCE(c.parent_ib_id, IFNULL(NULL, 0))");
    cases.put("7 行构造", "SELECT 1 FROM customer c JOIN ib_node n ON (n.id, n.status) = (c.parent_ib_id, 'ACTIVE')");
    cases.put("8 行构造 IN 子查询", "SELECT 1 FROM customer c WHERE (c.parent_ib_id, 1) IN (SELECT n.id, 1 FROM ib_node n)");
    cases.put("9 CTE 列改名", "WITH p (pid) AS (SELECT parent_ib_id FROM customer) SELECT 1 FROM p JOIN ib_node n ON n.id = p.pid");
    cases.put("10 派生表改名", "SELECT 1 FROM (SELECT c.parent_ib_id AS pid FROM customer c) d JOIN ib_node n ON n.id = d.pid");
    cases.put("11 别名遮蔽（子查询里同名别名不能改掉外层的别名）", "SELECT 1 FROM customer a JOIN ib_node b ON b.id = a.parent_ib_id"
        + " WHERE EXISTS (SELECT 1 FROM ib_node a WHERE a.id = b.id)");
    cases.put("11b 别名遮蔽（外层同名别名不能盖住内层）", "SELECT 1 FROM customer x WHERE EXISTS (SELECT 1 FROM ib_node x JOIN customer c ON c.parent_ib_id = x.id)");
    cases.put("12 关联子查询引用外层", "SELECT 1 FROM ib_node n WHERE EXISTS (SELECT 1 FROM customer c WHERE c.parent_ib_id = n.id)");
    cases.put("13 ib_application.parent_ib_id = customer.id", "SELECT 1 FROM ib_application x JOIN customer pc ON pc.id = x.parent_ib_id");
    cases.put("14 ib_move_order.new_parent_ib_id = customer.id", "SELECT 1 FROM ib_move_order x JOIN customer nc ON nc.id = x.new_parent_ib_id");
    cases.put("15 ib_parent_log.parent_ib_id = customer.id", "SELECT 1 FROM ib_parent_log l JOIN customer c ON c.id = l.parent_ib_id");
    cases.put("16 不写别名 + 反引号 + 库名", "SELECT 1 FROM `crm`.`customer` JOIN ib_node ON ib_node.id = customer.parent_ib_id");
    cases.put("17 CASE", "SELECT 1 FROM customer c JOIN ib_node n ON n.id = CASE WHEN c.id > 0 THEN c.parent_ib_id END");
    cases.put("18 UPDATE … SET", "UPDATE ib_node n JOIN customer c ON c.id = n.customer_id SET n.parent_ib_id = c.parent_ib_id");
    cases.put("19 INSERT … SELECT", "INSERT INTO ib_parent_log (ib_id, parent_ib_id) SELECT n.id, c.parent_ib_id FROM ib_node n JOIN customer c ON c.id = n.customer_id");
    cases.put("20 IN 列表", "SELECT 1 FROM customer c, ib_node n WHERE n.id IN (c.parent_ib_id, 0)");
    cases.put("21 方法调用处断开", "SELECT n.id FROM ib_node n JOIN customer c ON c.id = n.parent_ib_id WHERE n.id IN ( ?");
    cases.put("22 UNION 后的派生表", "SELECT 1 FROM (SELECT n.id AS v FROM ib_node n UNION SELECT c.id FROM customer c WHERE 1 = 0) d JOIN customer c2"
        + " ON c2.parent_ib_id = d.v");
    List<String> missed = new ArrayList<>();
    cases.forEach((name, sql) -> {
      List<String> p = problems(sql);
      if (p == null || p.isEmpty()) missed.add(name + "：" + (p == null ? "解析不了" : "没报") + "：" + sql);
    });
    assertThat(missed).isEmpty();
  }

  @Test
  @DisplayName("拦不了的写法记在这里（类说明第 1～4 条）：分两句查、没登记的列、认不出属于谁的不带前缀列——这几条现在确实不报")
  void 拦不了的写法记在这里() {
    // 1 分两句查：第二句单看是对的
    assertThat(problems("SELECT pc.name FROM ib_node n JOIN customer pc ON pc.id = n.customer_id WHERE n.id = ?")).isEmpty();
    // 3 不带前缀、两边都有的列：认不出属于谁
    assertThat(problems("SELECT 1 FROM customer c JOIN ib_node n ON n.customer_id = c.id WHERE id = parent_ib_id")).isEmpty();
    // 4 没登记的列
    assertThat(problems("SELECT 1 FROM customer c JOIN some_new_table t ON t.ib_ref = c.id")).isEmpty();
  }
}
