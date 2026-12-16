package net.exylia.exyliaEconomy.command;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Shows a balance-changing subcommand to whoever may run it in at least one currency
 * ({@code exyliaeconomy.admin.<value>[.<currency>]} or the whole admin node); the action
 * checks the currency itself.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface BalanceChange {

    /** {@code give}, {@code take}, {@code set} or {@code reset}. */
    String value();
}
