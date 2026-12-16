package net.exylia.exyliaEconomy.command;

import net.exylia.lib.command.lamp.Ids;

import net.exylia.exyliaEconomy.ExyliaEconomy;
import net.exylia.exyliaEconomy.config.EconomyMessages;
import net.exylia.exyliaEconomy.manager.CurrencyStore;
import net.exylia.exyliaEconomy.manager.StoredEconomy;
import net.exylia.exyliaEconomy.menu.CurrencyAdminMenus;
import net.exylia.exyliaEconomy.service.DemoData;
import net.exylia.exyliaEconomy.service.EconomyActions;
import net.exylia.exyliaEconomy.service.LedgerTools;
import net.exylia.exyliaEconomy.Permissions;
import net.exylia.lib.player.PlayerTarget;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import revxrsal.commands.annotation.Command;
import revxrsal.commands.annotation.CommandPlaceholder;
import revxrsal.commands.annotation.Default;
import revxrsal.commands.annotation.Flag;
import revxrsal.commands.annotation.Optional;
import revxrsal.commands.annotation.Subcommand;
import revxrsal.commands.annotation.Suggest;
import revxrsal.commands.bukkit.actor.BukkitCommandActor;
import revxrsal.commands.bukkit.annotation.CommandPermission;
import revxrsal.commands.node.ExecutionContext;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * {@code /economyadmin}: everything that changes somebody else's money.
 *
 * <p>Its own command rather than more subcommands of {@code /economy}, so what
 * a player may run and what an administrator may run are two different words.
 * The old spellings — {@code /eco give ...} — still work, because they are
 * written into reward and crate configurations on every server that has one,
 * and a command that silently stops paying is a bug nobody sees for a week.
 *
 * <p>Targets are {@link PlayerTarget}: money outlives a session, so every one
 * of these works on somebody who is not here.
 */
@Command({"economyadmin", "ecoadmin", "eadmin"})
// Permissions sit on each method, not here: give, take and set may be granted per currency
// without the rest of the command.
public final class EconomyAdminCommand {

    private final EconomyActions actions = new EconomyActions();
    private final LedgerTools ledger = new LedgerTools();
    private final DemoData demo = new DemoData();

    /** The currencies, to create, edit and delete in game. */
    @CommandPlaceholder
    @CommandPermission(Permissions.ADMIN)
    public void open(Player player) {
        CurrencyStore store = StoredEconomy.store();
        if (store == null) {
            ExyliaEconomy.getInstance().getMessages().send(player, EconomyMessages.get().economyOff());
            return;
        }
        CurrencyAdminMenus.openList(player, store);
    }

    @Subcommand("give")
    @BalanceChange("give")
    public void give(CommandSender sender, PlayerTarget player, String amount,
                     @Optional @Ids("currency") String currency,
                     @Flag("id") @Optional String order) {
        actions.give(sender, currency, player.typed(), amount, order);
    }

    /** Gives every player online an amount; asks first, then {@code confirm} sends it. */
    @Subcommand("giveall")
    @BalanceChange("give")
    public void giveAll(CommandSender sender,
                        @Ids("currency") String currency, String amount,
                        @Optional @Suggest("confirm") String confirm) {
        actions.giveAll(sender, currency, amount, "confirm".equalsIgnoreCase(confirm));
    }

    @Subcommand("take")
    @BalanceChange("take")
    public void take(CommandSender sender, PlayerTarget player, String amount,
                     @Optional @Ids("currency") String currency,
                     @Flag("id") @Optional String order) {
        actions.take(sender, currency, player.typed(), amount, order);
    }

    @Subcommand("set")
    @BalanceChange("set")
    public void set(CommandSender sender, PlayerTarget player, String amount,
                    @Optional @Ids("currency") String currency) {
        actions.set(sender, currency, player.typed(), amount);
    }

    @Subcommand("reset")
    @CommandPermission(Permissions.ADMIN)
    public void reset(CommandSender sender, PlayerTarget player,
                      @Optional @Ids("currency") String currency,
                      @Optional @Suggest("confirm") String confirm) {
        if (confirm == null && "confirm".equalsIgnoreCase(currency)) {
            currency = null;
            confirm = "confirm";
        }
        actions.reset(sender, currency, player.typed(), "confirm".equalsIgnoreCase(confirm));
    }

    /** Copies every known balance from one currency into another. Refused a second time unless {@code again}. */
    @Subcommand("import")
    @CommandPermission(Permissions.ADMIN)
    public void importFrom(CommandSender sender,
                           @Ids("currency") String from,
                           @Ids("currency") String into,
                           @Optional String again) {
        actions.importFrom(sender, from, into, "again".equalsIgnoreCase(again));
    }

    /**
     * Reads the messages and the menus again, and the currencies and settings from the
     * database: the same as another server announcing an admin's edit.
     */
    @Subcommand("reload")
    @CommandPermission(Permissions.ADMIN)
    public void reload(CommandSender sender) {
        ExyliaEconomy.getInstance().getReloads().run(sender);
    }

    /** A player's ledger lines with their ids, ten a page. */
    @Subcommand("log")
    @CommandPermission(Permissions.ADMIN)
    public void log(CommandSender sender, PlayerTarget player,
                    @Optional @Ids("currency") String currency,
                    @Default("1") int page) {
        // '/eadmin log Steve 2' is page 2 of the default currency, not a currency called 2.
        if (currency != null && currency.matches("\\d{1,9}") && EconomyActions.currency(currency).isEmpty()) {
            ledger.log(sender, player.typed(), null, Integer.parseInt(currency));
            return;
        }
        ledger.log(sender, player.typed(), currency, page);
    }

    /** Writes ledger lines to a CSV under exports/, every currency or one, optionally only the last days. */
    @Subcommand("export")
    @CommandPermission(Permissions.ADMIN)
    public void export(CommandSender sender, @Ids("export-scope") String currency, @Default("0") int days) {
        ledger.export(sender, currency, days);
    }

    /** Reverts a player's movements in a window ({@code 1h}, {@code 2d}) or one entry ({@code #42}), asking first. */
    @Subcommand("rollback")
    @CommandPermission(Permissions.ADMIN)
    public void rollback(CommandSender sender, PlayerTarget player, @Suggest({"1h", "1d", "#"}) String window,
                         @Optional @Ids("currency") String currency,
                         @Optional @Suggest("confirm") String confirm) {
        boolean confirmed = "confirm".equalsIgnoreCase(confirm);
        if (confirm == null && "confirm".equalsIgnoreCase(currency)) {
            currency = null;
            confirmed = true;
        }
        ledger.rollback(sender, player.typed(), window, currency, confirmed);
    }

    /** Every currency the server runs, with its id and what keeps it. */
    @Subcommand("currencies")
    @CommandPermission(Permissions.ADMIN)
    public void currencies(CommandSender sender) {
        if (sender instanceof Player player) {
            open(player);
            return;
        }
        actions.currencies(sender);
    }

    /** Fills the boards with made-up players for screenshots. Test servers only. */
    @Subcommand("demo seed")
    @CommandPermission(Permissions.ADMIN)
    public void demoSeed(CommandSender sender) {
        demo.seed(sender);
    }

    /** Removes what {@code demo seed} added, and takes back the sender's grant. */
    @Subcommand("demo clear")
    @CommandPermission(Permissions.ADMIN)
    public void demoClear(CommandSender sender) {
        demo.clear(sender);
    }
}
