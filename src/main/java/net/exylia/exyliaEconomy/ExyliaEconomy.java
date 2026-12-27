package net.exylia.exyliaEconomy;

import net.exylia.lib.text.Text;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.exylia.exyliaEconomy.ExyliaEconomy;
import lombok.Getter;
import net.exylia.exyliaEconomy.action.EconomyActionRegister;
import net.exylia.exyliaEconomy.command.AliasCommands;
import net.exylia.exyliaEconomy.command.BalanceCommand;
import net.exylia.exyliaEconomy.command.BalanceTopCommand;
import net.exylia.exyliaEconomy.command.EconomyAdminCommand;
import net.exylia.exyliaEconomy.command.EconomyCommand;
import net.exylia.exyliaEconomy.command.PayCommand;
import net.exylia.exyliaEconomy.command.PayToggleCommand;
import net.exylia.exyliaEconomy.command.WalletCommand;
import net.exylia.exyliaEconomy.command.WithdrawCommand;
import net.exylia.exyliaEconomy.command.DepositCommand;
import net.exylia.lib.text.PluginMessages;
import net.exylia.lib.text.Values;
import net.exylia.exyliaEconomy.config.EconomyMessages;
import net.exylia.exyliaEconomy.database.EconomySettingsRow;
import net.exylia.exyliaEconomy.manager.StoredEconomy;
import net.exylia.exyliaEconomy.menu.EconomyMenus;
import net.exylia.exyliaEconomy.placeholder.EconomyPlaceholder;
import net.exylia.exyliaEconomy.service.EconomyActions;
import net.exylia.exyliaEconomy.service.BanknoteService;
import net.exylia.exyliaEconomy.service.Interest;
import net.exylia.exyliaEconomy.service.PayNotices;
import net.exylia.lib.action.Actions;
import net.exylia.lib.action.PluginActions;
import net.exylia.lib.config.Configs;
import net.exylia.lib.config.Languages;
import net.exylia.lib.debug.Debug;
import net.exylia.lib.input.Inputs;
import net.exylia.lib.input.PluginInputs;
import net.exylia.lib.log.Logs;
import net.exylia.lib.reload.Reloads;
import net.exylia.lib.task.TaskScheduler;
import net.exylia.lib.task.Tasks;
import net.exylia.lib.text.Prefixes;
import net.exylia.lib.util.reward.OverflowPolicy;
import net.exylia.lib.util.reward.PendingRewards;
import net.exylia.lib.util.reward.PluginRewards;
import net.exylia.lib.util.reward.Rewards;
import org.bukkit.Server;
import org.bukkit.plugin.java.JavaPlugin;
import net.exylia.lib.command.lamp.ExyliaLamp;
import revxrsal.commands.bukkit.actor.BukkitCommandActor;
import revxrsal.commands.Lamp;


/**
 * ExyliaEconomy: the server's own currencies, kept in the database and shared across a network,
 * and the player's side of every economy — {@code /economy}, {@code /wallet} and one command per
 * currency.
 *
 * <p>ExyliaLib only talks to economies and keeps none itself. This plugin is one of them: its
 * stored, item and experience currencies register with the library's {@code Economy} facade, so
 * any plugin pays and charges them through ExyliaLib alone, and one of them can be published to
 * Vault for the plugins that only speak Vault.
 *
 * <p>Not the Bukkit plugin itself: {@link ExyliaEconomyPlugin} is, so it can install ExyliaLib
 * when the server lacks it. Every library view is asked for with {@link #plugin}, because the
 * library keys its per-plugin views by Bukkit plugin.
 */
@Getter
public final class ExyliaEconomy {

    /** The namespace the menu buttons' actions are written against. */
    private static final String NAMESPACE = "exyliaeconomy";

    @Getter
    private static ExyliaEconomy instance;

    /** The Bukkit plugin that started this core. */
    private JavaPlugin plugin;

    private TaskScheduler tasks;
    private PluginMessages messages;
    private Debug debug;
    private PluginInputs inputs;
    private PluginRewards rewards;
    private PluginActions actions;
    private EconomyMenus menus;
    private Reloads reloads;
    private PayNotices payNotices;
    private BanknoteService banknotes;
    private Interest interest;

    public Server getServer() {
        return plugin.getServer();
    }

    /** Starts every module on the Bukkit plugin that loaded this core. */
    public void start(JavaPlugin plugin) {
        instance = this;
        this.plugin = plugin;

        debug = Debug.of(plugin);
        messages = PluginMessages.of(plugin);
        Logs.of(plugin).action("pay", "GOLD_NUGGET")
                .action("give", "GOLD_INGOT").action("take", "GOLD_INGOT").action("set", "GOLD_INGOT")
                .action("reset", "GOLD_INGOT").action("giveall", "GOLD_INGOT");

        tasks = Tasks.of(plugin);
        inputs = Inputs.of(plugin);
        // Item and experience currencies pay through these. A payment to somebody who is not here,
        // or whose inventory is full, waits in the table and is handed over on their next join.
        rewards = Rewards.of(plugin)
                .overflow(OverflowPolicy.QUEUE)
                .pending(PendingRewards.database(plugin))
                .claimOnJoin((viewer, delivery) -> {
                    if (delivery.given() <= 0) return;
                    getMessages().send(viewer, EconomyMessages.get().rewardsDelivered(),
                            Values.of().put("amount", delivery.given()));
                });

        loadConfigs();
        debug.motd();

        actions = Actions.of(plugin, NAMESPACE);
        new EconomyActionRegister(this).registerAll();
        // After the actions: compiling a menu resolves every action its buttons name.
        menus = new EconomyMenus(this, NAMESPACE);
        menus.load();

        // Here, during enable, and not later: the Vault bridge registers as it is built, and a
        // plugin that looks for Vault in its own enable must find it.
        StoredEconomy.init(plugin, () -> {
            AliasCommands.install(plugin, new EconomyActions());
            applySettings();
        });
        EconomyPlaceholder.register(plugin);
        payNotices = new PayNotices(plugin);
        getServer().getPluginManager().registerEvents(payNotices, plugin);
        banknotes = new BanknoteService(plugin);
        getServer().getPluginManager().registerEvents(banknotes, plugin);
        interest = new Interest(plugin);
        interest.start();

        // Suggested, not checked: a currency may be named by an alias, and the command answers a miss itself.
        Lamp<BukkitCommandActor> lamp = ExyliaLamp.of(plugin)
                .configure(builder -> builder.permissionForAnnotation(net.exylia.exyliaEconomy.command.BalanceChange.class,
                        change -> actor -> Permissions.canChangeAny(actor.sender(), change.value())))
                .suggest("currency", sender -> usable(sender))
                // The first word of /economy balance may be a currency or somebody else's name.
                .suggest("currency-or-player", sender -> {
                    java.util.List<String> options = new java.util.ArrayList<>(usable(sender));
                    if (sender.hasPermission(Permissions.OTHERS)) options.addAll(net.exylia.lib.player.ExyliaPlayers.names());
                    return options;
                })
                .suggest("export-scope", sender -> {
                    java.util.List<String> options = new java.util.ArrayList<>(usable(sender));
                    options.add(0, "all");
                    return options;
                })
                .build();
        lamp.register(new EconomyCommand());
        lamp.register(new EconomyAdminCommand());
        // The spellings every player already knows, all on the default currency: the
        // multi-currency answer is /wallet.
        lamp.register(new BalanceCommand());
        lamp.register(new PayCommand());
        lamp.register(new PayToggleCommand());
        lamp.register(new BalanceTopCommand());
        lamp.register(new WalletCommand());
        lamp.register(new WithdrawCommand());
        lamp.register(new DepositCommand());

        loadReloads();
        net.exylia.exyliaEconomy.web.EconomyWeb.register(plugin);
        debug.success("ExyliaEconomy enabled");
    }

    /** The currencies this sender may use, in display order. */
    private static java.util.List<String> usable(org.bukkit.command.CommandSender sender) {
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (String id : net.exylia.lib.economy.Economy.ordered()) {
            if (net.exylia.lib.economy.Economy.canUse(sender, id)) ids.add(id);
        }
        return ids;
    }

    /** Releases what {@link #start} set up, waiting for the queued balance writes. */
    public void shutdown() {
        AliasCommands.uninstall();
        if (interest != null) interest.stop();
        // Before the library lets the database go: shutdown waits, bounded, for every queued balance write.
        StoredEconomy.shutdown();
        // Everything else the library owns for this plugin — menus, actions, inputs, placeholders,
        // tasks — is released by the library on plugin disable.
        instance = null;
        if (debug != null) debug.success("ExyliaEconomy disabled");
    }

    /**
     * Reads the messages.
     *
     * <p>{@link Prefixes#set} is what makes every {@code %prefix%} in {@code messages.yml} arrive
     * as the prefix, and it is repeated after each reload so an edited prefix applies at once.
     */
    private void loadConfigs() {
        // Nothing chosen yet: the database answers after the first tick, and applySettings follows.
        Languages.use(plugin, null);
        EconomyMessages.install(Configs.define(plugin, "messages", EconomyMessages.class).translated().load());
        applyConfigs();
    }

    /** What has to follow every read of the files. */
    private void applyConfigs() {
        Prefixes.set(plugin, EconomyMessages.get().prefix());
        // Below 1.21.4 <!shadow> is not a tag and would be printed: there it means nothing.
        if (PlainTextComponentSerializer.plainText().serialize(Text.of("<!shadow>").build()).contains("shadow")) {
            Text.tag(TagResolver.resolver("!shadow", Tag.styling()));
        }
    }

    /**
     * Applies the economy-wide settings after every read of them: this server's
     * edit, another server's, or a reload.
     *
     * <p>The files first load before the database answers, in ExyliaLib's
     * language; once the settings arrive, a different language reads the
     * messages and menus again in it.
     */
    private void applySettings() {
        EconomySettingsRow settings = StoredEconomy.settings();
        debug.enabled(settings.debug());
        String before = Languages.code(plugin);
        Languages.use(plugin, settings.languageOrDefault());
        String language = Languages.code(plugin);
        if (language.equals(before)) return;
        Configs.reloadAll(plugin);
        applyConfigs();
        if (menus != null) menus.reload();
        debug.log("Economy: menus and messages now in '" + language + "'.");
    }

    /**
     * Declares what {@code /economyadmin reload} does.
     *
     * <p>Menus are also a library-reload step: their items hold the parsed palette, so a recolour
     * through {@code /exylialib reload} would otherwise leave them on the old one.
     */
    private void loadReloads() {
        reloads = Reloads.of(plugin)
                .step("configs", () -> {
                    Configs.reloadAll(plugin);
                    applyConfigs();
                })
                // Read off the game thread and applied back on it; the alias commands follow.
                .step("currencies", StoredEconomy::reload)
                .stepAlsoOnLibraryReload("menus", menus::reload);
    }
}
