package com.somnisense.advanced.security;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * ThreadLocal holder for {@link DbExecutionContext}. ThreadLocal alone never
 * provides database isolation; {@link TenantContextJpaTransactionManager} binds the
 * snapshot into PostgreSQL via transaction-local {@code set_config(..., true)}.
 */
public final class DbContextHolder {

    private static final ThreadLocal<DbExecutionContext> CONTEXT = new ThreadLocal<>();

    private DbContextHolder() {
    }

    public static DbExecutionContext get() {
        return CONTEXT.get();
    }

    public static DbExecutionContext getOrEmpty() {
        DbExecutionContext current = CONTEXT.get();
        return current != null ? current : DbExecutionContext.empty();
    }

    public static void set(DbExecutionContext context) {
        if (context == null) {
            CONTEXT.remove();
        } else {
            CONTEXT.set(context);
        }
    }

    public static void clear() {
        CONTEXT.remove();
    }

    public static <T> T runWithContext(DbExecutionContext context, Supplier<T> action) {
        Objects.requireNonNull(action, "action must not be null");
        DbExecutionContext previous = CONTEXT.get();
        set(context);
        try {
            return action.get();
        } finally {
            set(previous);
        }
    }

    public static void runWithContextVoid(DbExecutionContext context, Runnable action) {
        Objects.requireNonNull(action, "action must not be null");
        DbExecutionContext previous = CONTEXT.get();
        set(context);
        try {
            action.run();
        } finally {
            set(previous);
        }
    }
}
