package com.jujin.harness.factor.dsl;

import java.util.List;

/** 因子 DSL AST（v1）。 */
public final class FactorAst {

    public enum Type { NUMBER, BOOL, CATEGORY, NULL }

    public sealed interface Expr permits Num, BoolLit, Field, ParamRef, Unary, Binary, Call {}

    public record Num(double value) implements Expr {}
    public record BoolLit(boolean value) implements Expr {}
    public record Field(String name) implements Expr {}
    public record ParamRef(String name) implements Expr {}
    public record Unary(String op, Expr operand) implements Expr {}
    public record Binary(String op, Expr left, Expr right) implements Expr {}
    public record Call(String name, List<Expr> args) implements Expr {}

    public record ParamDecl(String name, String type, Object defaultValue,
                            Double min, Double max, boolean hasRange) {}

    public record ParsedFactor(
        String id,
        String description,
        List<ParamDecl> params,
        Expr value,
        String normalize,
        Integer minHistory,
        List<String> tags
    ) {}

    public record ParseError(String code, String message, int line, int column) {}

    public static final class DslException extends RuntimeException {
        public final String code;
        public final int line;
        public final int column;

        public DslException(String code, String message, int line, int column) {
            super(message);
            this.code = code;
            this.line = line;
            this.column = column;
        }
    }

    private FactorAst() {}
}
