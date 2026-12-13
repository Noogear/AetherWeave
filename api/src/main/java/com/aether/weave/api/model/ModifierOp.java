package com.aether.weave.api.model;

import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * Arithmetic operator applied by an event-value modifier ({@code modifiers:}).
 */
public enum ModifierOp {
    SET {
        @Override
        public double apply(double current, double value) {
            return value;
        }
    },
    ADD {
        @Override
        public double apply(double current, double value) {
            return current + value;
        }
    },
    SUB {
        @Override
        public double apply(double current, double value) {
            return current - value;
        }
    },
    MUL {
        @Override
        public double apply(double current, double value) {
            return current * value;
        }
    };

    public abstract double apply(double current, double value);

    public static ModifierOp fromSymbol(@Nullable String symbol) {
        if (symbol == null || symbol.isBlank()) return SET;
        return switch (symbol.trim().toLowerCase(Locale.ROOT)) {
            case "*", "mul" -> MUL;
            case "+", "add" -> ADD;
            case "-", "sub" -> SUB;
            default -> SET;
        };
    }
}
