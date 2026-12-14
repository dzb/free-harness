package com.jujin.harness.factor.dsl;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 因子 DSL v1 解析器（文档文法）：词法 → 递归下降 AST → 资源上限。
 *
 * <p>只接受声明式表达式；不支持脚本/反射/任意函数。比较运算禁止链式。
 */
public final class FactorDslParser {

    public static final int MAX_SOURCE_BYTES = 64 * 1024;
    public static final int MAX_NODES = 256;
    public static final int MAX_DEPTH = 32;
    public static final int MAX_PARAMS = 16;

    private final String src;
    private final List<Token> tokens = new ArrayList<>();
    private int pos;
    private int nodes;
    private int depth;

    private FactorDslParser(String source) {
        this.src = source;
        lex();
    }

    public static FactorAst.ParsedFactor parse(String source) {
        if (source == null) throw err("PARSE_ERROR", "source 不能为空", 1, 1);
        if (source.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_SOURCE_BYTES) {
            throw err("LIMIT_EXCEEDED", "source 超过 64 KiB", 1, 1);
        }
        String lf = source.replace("\r\n", "\n").replace('\r', '\n');
        return new FactorDslParser(lf).document();
    }

    // ── 词法 ─────────────────────────────────────────────

    private enum Kind { IDENT, PARAM, NUMBER, STRING, SYM, EOF }

    private record Token(Kind kind, String text, double num, int line, int col) {}

    private void lex() {
        int i = 0, line = 1, col = 1;
        int n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (c == '\n') { i++; line++; col = 1; continue; }
            if (Character.isWhitespace(c)) { i++; col++; continue; }
            if (c == '#' || (c == '/' && i + 1 < n && src.charAt(i + 1) == '/')) {
                while (i < n && src.charAt(i) != '\n') { i++; col++; }
                continue;
            }
            int startLine = line, startCol = col;
            if (Character.isLetter(c) || c == '_') {
                int j = i;
                while (j < n && (Character.isLetterOrDigit(src.charAt(j)) || src.charAt(j) == '_')) j++;
                tokens.add(new Token(Kind.IDENT, src.substring(i, j), 0, startLine, startCol));
                col += j - i; i = j; continue;
            }
            if (c == '$') {
                int j = i + 1;
                if (j >= n || !(Character.isLetter(src.charAt(j)) || src.charAt(j) == '_')) {
                    throw err("PARSE_ERROR", "参数引用需要标识符", startLine, startCol);
                }
                while (j < n && (Character.isLetterOrDigit(src.charAt(j)) || src.charAt(j) == '_')) j++;
                tokens.add(new Token(Kind.PARAM, src.substring(i + 1, j), 0, startLine, startCol));
                col += j - i; i = j; continue;
            }
            if (Character.isDigit(c)) {
                int j = i;
                while (j < n && Character.isDigit(src.charAt(j))) j++;
                boolean fl = false;
                if (j < n && src.charAt(j) == '.') {
                    fl = true; j++;
                    int k = j;
                    while (j < n && Character.isDigit(src.charAt(j))) j++;
                    if (j == k) throw err("PARSE_ERROR", "小数点后缺数字", startLine, startCol);
                }
                if (j < n && (src.charAt(j) == 'e' || src.charAt(j) == 'E')) {
                    fl = true;
                    int k = ++j;
                    if (j < n && (src.charAt(j) == '+' || src.charAt(j) == '-')) j++;
                    int d = j;
                    while (j < n && Character.isDigit(src.charAt(j))) j++;
                    if (j == d) throw err("PARSE_ERROR", "指数缺数字", startLine, startCol);
                }
                String t = src.substring(i, j);
                tokens.add(new Token(Kind.NUMBER, t, Double.parseDouble(t), startLine, startCol));
                col += j - i; i = j; continue;
            }
            if (c == '"') {
                var sb = new StringBuilder();
                int j = i + 1;
                while (j < n && src.charAt(j) != '"') {
                    char ch = src.charAt(j);
                    if (ch == '\\') {
                        if (j + 1 >= n) throw err("PARSE_ERROR", "字符串未闭合", startLine, startCol);
                        char e = src.charAt(++j);
                        switch (e) {
                            case '"' -> sb.append('"');
                            case '\\' -> sb.append('\\');
                            case 'n' -> sb.append('\n');
                            case 't' -> sb.append('\t');
                            default -> throw err("PARSE_ERROR", "非法转义 \\" + e, line, col);
                        }
                    } else sb.append(ch);
                    j++;
                }
                if (j >= n) throw err("PARSE_ERROR", "字符串未闭合", startLine, startCol);
                tokens.add(new Token(Kind.STRING, sb.toString(), 0, startLine, startCol));
                col += j - i + 1; i = j + 1; continue;
            }
            String two = i + 1 < n ? src.substring(i, i + 2) : "";
            if (List.of("==", "!=", "<=", ">=").contains(two)) {
                tokens.add(new Token(Kind.SYM, two, 0, startLine, startCol));
                i += 2; col += 2; continue;
            }
            if ("{}:;,[]()+-*/%<>=!".indexOf(c) >= 0) {
                tokens.add(new Token(Kind.SYM, String.valueOf(c), 0, startLine, startCol));
                i++; col++; continue;
            }
            throw err("PARSE_ERROR", "非法字符: " + c, startLine, startCol);
        }
        tokens.add(new Token(Kind.EOF, "", 0, line, col));
    }

    // ── 语法 ─────────────────────────────────────────────

    private FactorAst.ParsedFactor document() {
        expectIdent("factor");
        String id = expect(Kind.IDENT, "factor 后需要标识符").text();
        expectSym("{");
        String description = "";
        List<FactorAst.ParamDecl> params = List.of();
        FactorAst.Expr value = null;
        String normalize = "rank";
        Integer minHistory = null;
        List<String> tags = List.of();
        boolean seenValue = false;
        while (!peekSym("}")) {
            Token key = expect(Kind.IDENT, "缺少元数据字段");
            switch (key.text()) {
                case "description" -> {
                    expectSym(":");
                    description = expect(Kind.STRING, "description 需要字符串").text();
                    expectSym(";");
                }
                case "params" -> {
                    expectSym(":");
                    expectSym("{");
                    var list = new ArrayList<FactorAst.ParamDecl>();
                    while (!peekSym("}")) list.add(paramDecl());
                    expectSym("}");
                    params = List.copyOf(list);
                }
                case "value" -> {
                    if (seenValue) throw errAt("PARSE_ERROR", "value 只能出现一次", key);
                    expectSym(":");
                    value = expr();
                    nodes++;
                    if (nodes > MAX_NODES) throw errAt("LIMIT_EXCEEDED", "AST 节点超过 256", key);
                    expectSym(";");
                    seenValue = true;
                }
                case "normalize" -> {
                    expectSym(":");
                    Token t = expect(Kind.IDENT, "normalize 需要 rank|zscore");
                    if (!t.text().equals("rank") && !t.text().equals("zscore")) {
                        throw errAt("TYPE_ERROR", "normalize 只允许 rank|zscore", t);
                    }
                    normalize = t.text();
                    expectSym(";");
                }
                case "min_history" -> {
                    expectSym(":");
                    Token t = expect(Kind.NUMBER, "min_history 需要整数");
                    if (t.text().contains(".") || t.text().contains("e") || t.text().contains("E")) {
                        throw errAt("TYPE_ERROR", "min_history 必须是整数", t);
                    }
                    int v = (int) t.num();
                    if (v < 0 || v > 400) throw errAt("LIMIT_EXCEEDED", "min_history 需在 0-400", t);
                    minHistory = v;
                    expectSym(";");
                }
                case "tags" -> {
                    expectSym(":");
                    expectSym("[");
                    var ts = new ArrayList<String>();
                    if (!peekSym("]")) {
                        ts.add(expect(Kind.STRING, "tags 需要字符串").text());
                        while (peekSym(",")) { expectSym(","); ts.add(expect(Kind.STRING, "tags 需要字符串").text()); }
                    }
                    expectSym("]");
                    expectSym(";");
                    tags = List.copyOf(ts);
                }
                default -> throw errAt("PARSE_ERROR", "未知元数据: " + key.text(), key);
            }
        }
        expectSym("}");
        expect(Kind.EOF, "文档结束后存在多余内容");
        if (value == null) throw err("PARSE_ERROR", "缺少 value", 1, 1);
        if (params.size() > MAX_PARAMS) throw err("LIMIT_EXCEEDED", "参数最多 16 个", 1, 1);
        return new FactorAst.ParsedFactor(id, description, params, value, normalize,
            minHistory, tags);
    }

    private FactorAst.ParamDecl paramDecl() {
        Token name = expect(Kind.IDENT, "参数名需要标识符");
        expectSym(":");
        Token type = expect(Kind.IDENT, "参数类型需要 int|float|bool");
        if (!List.of("int", "float", "bool").contains(type.text())) {
            throw errAt("TYPE_ERROR", "参数类型只允许 int|float|bool", type);
        }
        Object def = null;
        if (peekSym("=")) { expectSym("="); def = literal(type.text()); }
        Double min = null, max = null;
        if (peekSym("[")) {
            expectSym("[");
            Token lo = expect(Kind.NUMBER, "范围下界需要数字");
            expectSym(",");
            Token hi = expect(Kind.NUMBER, "范围上界需要数字");
            expectSym("]");
            min = lo.num(); max = hi.num();
            if (min > max) throw errAt("PARAM_OUT_OF_RANGE", "参数范围下界大于上界", lo);
            if (type.text().equals("int") && (!isInt(lo) || !isInt(hi))) {
                throw errAt("TYPE_ERROR", "int 参数范围必须是整数", lo);
            }
        }
        expectSym(";");
        return new FactorAst.ParamDecl(name.text(), type.text(), def, min, max,
            min != null && max != null);
    }

    private Object literal(String type) {
        if (type.equals("bool")) {
            Token t = expect(Kind.IDENT, "bool 默认值需要 true|false");
            if (!t.text().equals("true") && !t.text().equals("false")) {
                throw errAt("TYPE_ERROR", "bool 默认值需要 true|false", t);
            }
            return Boolean.parseBoolean(t.text());
        }
        boolean neg = false;
        if (peekSym("-")) { expectSym("-"); neg = true; }
        Token t = expect(Kind.NUMBER, "参数默认值需要数字");
        double v = neg ? -t.num() : t.num();
        if (type.equals("int") && !isInt(t)) {
            throw errAt("TYPE_ERROR", "int 参数默认值必须是整数", t);
        }
        return v;
    }

    private static boolean isInt(Token t) {
        return !t.text().contains(".") && !t.text().contains("e") && !t.text().contains("E");
    }

    private FactorAst.Expr expr() { return orExpr(); }

    private FactorAst.Expr orExpr() {
        var left = andExpr();
        while (peekIdent("or")) {
            var op = next();
            left = bin("or", left, andExpr(), op);
        }
        return left;
    }

    private FactorAst.Expr andExpr() {
        var left = notExpr();
        while (peekIdent("and")) {
            var op = next();
            left = bin("and", left, notExpr(), op);
        }
        return left;
    }

    private FactorAst.Expr notExpr() {
        if (peekIdent("not")) {
            var op = next();
            enter();
            var e = bin("not", null, notExpr(), op);
            exit();
            return e;
        }
        return equality();
    }

    private FactorAst.Expr equality() {
        var left = comparison();
        if (peekSym("==") || peekSym("!=")) {
            var op = next();
            left = bin(op.text(), left, comparison(), op);
        }
        return left;
    }

    private FactorAst.Expr comparison() {
        var left = additive();
        if (peekSym("<") || peekSym("<=") || peekSym(">") || peekSym(">=")) {
            var op = next();
            left = bin(op.text(), left, additive(), op);
            if (peekSym("<") || peekSym("<=") || peekSym(">") || peekSym(">=")) {
                throw errAt("PARSE_ERROR", "不支持链式比较，请写成 a < b and b < c", peek());
            }
        }
        return left;
    }

    private FactorAst.Expr additive() {
        var left = multiplicative();
        while (peekSym("+") || peekSym("-")) {
            var op = next();
            left = bin(op.text(), left, multiplicative(), op);
        }
        return left;
    }

    private FactorAst.Expr multiplicative() {
        var left = unary();
        while (peekSym("*") || peekSym("/") || peekSym("%")) {
            var op = next();
            left = bin(op.text(), left, unary(), op);
        }
        return left;
    }

    private FactorAst.Expr unary() {
        if (peekSym("-")) {
            var op = next();
            enter();
            var e = new FactorAst.Unary("-", unary());
            exit();
            return e;
        }
        return primary();
    }

    private FactorAst.Expr primary() {
        Token t = peek();
        if (t.kind() == Kind.NUMBER) { next(); return num(t.num()); }
        if (t.kind() == Kind.PARAM) { next(); return new FactorAst.ParamRef(t.text()); }
        if (t.kind() == Kind.IDENT) {
            if (t.text().equals("true") || t.text().equals("false")) {
                next(); return bool(Boolean.parseBoolean(t.text()));
            }
            next();
            if (peekSym("(")) {
                expectSym("(");
                var args = new ArrayList<FactorAst.Expr>();
                if (!peekSym(")")) {
                    enter();
                    try {
                        args.add(expr());
                        while (peekSym(",")) { expectSym(","); args.add(expr()); }
                    } finally {
                        exit();
                    }
                }
                expectSym(")");
                return call(t.text(), args, t);
            }
            return field(t.text());
        }
        if (t.kind() == Kind.SYM && t.text().equals("(")) {
            next();
            enter();
            try {
                var e = expr();
                expectSym(")");
                return e;
            } finally {
                exit();
            }
        }
        throw errAt("PARSE_ERROR", "需要表达式", t);
    }

    private FactorAst.Expr num(double v) {
        countNode();
        return new FactorAst.Num(v);
    }

    private FactorAst.Expr bool(boolean v) {
        countNode();
        return new FactorAst.BoolLit(v);
    }

    private FactorAst.Expr field(String name) {
        countNode();
        return new FactorAst.Field(name);
    }

    private FactorAst.Expr call(String name, List<FactorAst.Expr> args, Token at) {
        countNode();
        return new FactorAst.Call(name, List.copyOf(args));
    }

    private FactorAst.Expr bin(String op, FactorAst.Expr l, FactorAst.Expr r, Token at) {
        countNode();
        return new FactorAst.Binary(op, l, r);
    }

    private void countNode() {
        nodes++;
        if (nodes > MAX_NODES) throw errAt("LIMIT_EXCEEDED", "AST 节点超过 256", peek());
    }

    private void enter() {
        depth++;
        if (depth > MAX_DEPTH) throw errAt("LIMIT_EXCEEDED", "AST 深度超过 32", peek());
    }

    private void exit() { depth--; }

    // ── 游标 ─────────────────────────────────────────────

    private Token peek() { return tokens.get(Math.min(pos, tokens.size() - 1)); }
    private Token next() { return tokens.get(Math.min(pos++, tokens.size() - 1)); }
    private boolean peekSym(String s) {
        var t = peek();
        return t.kind() == Kind.SYM && t.text().equals(s);
    }
    private boolean peekIdent(String s) {
        var t = peek();
        return t.kind() == Kind.IDENT && t.text().equals(s);
    }
    private void expectSym(String s) {
        if (!peekSym(s)) throw errAt("PARSE_ERROR", "期望 '" + s + "'", peek());
        next();
    }
    private Token expect(Kind kind, String message) {
        var t = peek();
        if (t.kind() != kind) throw errAt("PARSE_ERROR", message, t);
        return next();
    }
    private void expectIdent(String s) {
        if (!peekIdent(s)) throw errAt("PARSE_ERROR", "期望 '" + s + "'", peek());
        next();
    }

    private static FactorAst.DslException err(String code, String msg, int line, int col) {
        return new FactorAst.DslException(code, msg, line, col);
    }

    private static FactorAst.DslException errAt(String code, String msg, Token t) {
        return new FactorAst.DslException(code, msg, t.line(), t.col());
    }
}
