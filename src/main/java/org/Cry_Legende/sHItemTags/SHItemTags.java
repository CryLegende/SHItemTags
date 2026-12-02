package org.Cry_Legende.sHItemTags;

import de.tr7zw.nbtapi.NBT;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.StringUtil;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SHItemTags extends JavaPlugin implements CommandExecutor, TabCompleter {

    // Marqueur NBT d'ItemTags : les anciens tags restent reconnus
    private static final String NBT_KEY = "ItemTagType";
    private static final String NAME_TAG = "ITEM_NAME_TAG";
    private static final String PERM_GIVE = "shitemtags.admin.give";
    private static final String PERM_GIVEALL = "shitemtags.admin.giveall";
    private static final String PERM_RELOAD = "shitemtags.admin.reload";
    private static final Pattern HEX = Pattern.compile("&#([0-9a-fA-F]{6})");

    /** Réglages lus une fois par chargement (le clic droit et le contrôle d'un nom ne relisent pas la config). */
    record Settings(String cancelWord, int maxLength, BannedWords bannedWords, BannedWords imitations, String reservedChars,
                    Set<Material> bannedItems,
                    Material tagMaterial, boolean dialogs, int minProtocol, MenuLayout menu) {
    }

    /** Menu de pose : taille, cases et matériaux (config.yml › menu). */
    record MenuLayout(int size, int itemSlot, int glassSlot, int infoSlot, Material filler, Material info,
                      Material glassEmpty, Material glassOk, Material glassRefused) {
    }

    /** Listes de mots et d'items du serveur : celles du jar n'y sont jamais ajoutées. */
    private static final String[] CONTENT = {"mots-interdits.mots", "mots-interdits.morceaux", "mots-interdits.exceptions",
        "imitations.mots", "imitations.morceaux", "imitations.exceptions", "items-interdits"};

    private volatile YamlConfiguration messages = new YamlConfiguration();
    // config.yml lu par FichierConfig : complété des options nouvelles du jar, valeurs du jar par défaut
    private volatile YamlConfiguration config = new YamlConfiguration();
    private volatile Settings settings;
    private DialogBlindness blindness;
    private RenameFlow flow;
    // Remplace les Nametags d'un autre format par celui d'aujourd'hui ; matières relues si tag.materiau change au reload
    private ConversionObjets conversion;
    private Set<Material> materiauxConvertis = Set.of();

    @Override
    public void onEnable() {
        try {
            config = readConfig();
        } catch (IOException | InvalidConfigurationException e) {
            getLogger().warning("config.yml illisible, valeurs par défaut utilisées : " + firstLine(e));
            config = new YamlConfiguration();
            config.setDefaults(jarFile("config.yml"));
        }
        migrateMessages();
        try {
            messages = readMessages();
        } catch (IOException | InvalidConfigurationException e) {
            getLogger().warning("messages.yml illisible, textes par défaut utilisés : " + firstLine(e));
            messages = defaultMessages();
        }
        settings = readSettings(config);
        blindness = new DialogBlindness(this, config.getBoolean("aveugler-pendant-dialogues", true));
        flow = new RenameFlow(this, blindness);
        getServer().getPluginManager().registerEvents(flow, this);
        demarrerConversion();
        getCommand("shitemtags").setExecutor(this);
        getCommand("shitemtags").setTabCompleter(this);
    }

    @Override
    public void onDisable() {
        if (conversion != null) {
            conversion.arreter();
        }
        // Le tag n'est retiré qu'à la réussite d'un renommage : rien à rendre aux joueurs en cours
        if (flow != null) {
            flow.shutdown();
        }
        if (blindness != null) {
            blindness.shutdown();
        }
    }

    Settings settings() {
        return settings;
    }

    private Settings readSettings(FileConfiguration config) {
        Set<Material> items = EnumSet.noneOf(Material.class);
        for (String name : config.getStringList("items-interdits")) {
            // Identifiant du jeu ou ancien nom ; un nom inconnu est signalé et ignoré
            Material material = NomsJeu.materiau(name, null, null);
            if (material == null) {
                getLogger().warning("items-interdits : matériau inconnu " + name);
            } else {
                items.add(material);
            }
        }
        BannedWords words = config.isList("mots-interdits")
            // ancien format (simple liste) : chaque mot est cherché partout, comme avant
            ? new BannedWords(List.of(), config.getStringList("mots-interdits"), List.of())
            : new BannedWords(config.getStringList("mots-interdits.mots"), config.getStringList("mots-interdits.morceaux"),
                config.getStringList("mots-interdits.exceptions"));
        Material tag = NomsJeu.materiau(config.getString("tag.materiau", "NAME_TAG"), getLogger(), "config.yml, tag.materiau");
        return new Settings(
            config.getString("mot-annulation", "annuler"),
            config.getInt("longueur-max", 45),
            words,
            new BannedWords(config.getStringList("imitations.mots"), config.getStringList("imitations.morceaux"),
                config.getStringList("imitations.exceptions")),
            java.util.Objects.requireNonNullElse(config.getString("imitations.caracteres"), ""),
            items,
            tag == null ? Material.NAME_TAG : tag,
            config.getBoolean("dialogues.actif", true),
            config.getInt("dialogues.min-protocol", 771),
            readMenu(config));
    }

    /**
     * Section menu de config.yml. Une taille ou des cases incohérentes (hors du menu, deux fois la même) sont signalées
     * et remplacées par la disposition d'origine ; un matériau inconnu par celui d'origine.
     */
    private MenuLayout readMenu(FileConfiguration config) {
        int size = config.getInt("menu.lignes", 3) * 9;
        int item = config.getInt("menu.case-item", 13);
        int glass = config.getInt("menu.case-vitre", 15);
        int info = config.getInt("menu.case-info", 11);
        if (size < 9 || size > 54 || item == glass || item == info || glass == info
            || item < 0 || glass < 0 || info < 0 || item >= size || glass >= size || info >= size) {
            getLogger().warning("config.yml, menu : lignes ou cases incohérentes, disposition d'origine utilisée (3 lignes, cases 13, 15, 11).");
            size = 27;
            item = 13;
            glass = 15;
            info = 11;
        }
        return new MenuLayout(size, item, glass, info,
            menuMaterial(config, "menu.fond", Material.BLACK_STAINED_GLASS_PANE),
            menuMaterial(config, "menu.info", Material.NAME_TAG),
            menuMaterial(config, "menu.vitre-vide", Material.WHITE_STAINED_GLASS_PANE),
            menuMaterial(config, "menu.vitre-valider", Material.LIME_STAINED_GLASS_PANE),
            menuMaterial(config, "menu.vitre-refus", Material.RED_STAINED_GLASS_PANE));
    }

    private Material menuMaterial(FileConfiguration config, String path, Material fallback) {
        Material material = NomsJeu.materiau(config.getString(path), getLogger(), "config.yml, " + path);
        if (material != null && (!material.isItem() || material.isAir())) {
            getLogger().warning("config.yml, " + path + " : « " + material.getKey() + " » n'est pas un objet, " + fallback.getKey() + " utilisé.");
            material = null;
        }
        return material != null ? material : fallback;
    }

    // ------------------------------------------------------------------ tag

    private ItemStack createTag(int amount) {
        return createTag(amount, null);
    }

    /** Le Nametag d'aujourd'hui ; avec un nom, celui que le joueur lui a donné (enclume) au lieu du nom du plugin. */
    private ItemStack createTag(int amount, Component customName) {
        ItemStack tag = new ItemStack(settings.tagMaterial(), Math.max(1, amount));
        ItemMeta meta = tag.getItemMeta();
        if (customName == null) {
            meta.setDisplayName(color(config.getString("tag.nom", "")));
        } else {
            meta.displayName(customName);
        }
        meta.setLore(config.getStringList("tag.lore").stream().map(SHItemTags::color).toList());
        tag.setItemMeta(meta);
        NBT.modify(tag, nbt -> {
            nbt.setString(NBT_KEY, NAME_TAG);
        });
        return tag;
    }

    /** Les deux matières que isTag accepte : un tag donné avant un changement de tag.materiau reste reconnu. */
    private Set<Material> materiauxDuTag() {
        return EnumSet.of(Material.NAME_TAG, settings.tagMaterial());
    }

    private void demarrerConversion() {
        if (conversion != null) {
            conversion.arreter();
        }
        materiauxConvertis = materiauxDuTag();
        conversion = new ConversionObjets(this, materiauxConvertis, (objet, porteur) -> tagActuel(objet));
    }

    /**
     * Un Nametag d'un autre format devient celui que le plugin donne aujourd'hui, même quantité : les deux s'empilent.
     * C'est le cas des tags de l'ancien ItemTags passés par la mise à jour 1.20.5 du jeu : leur marque « masquer la
     * teinture » a fait naître une couleur de cuir (10511680) et un tooltip masqué, et leur texte n'a pas les marques
     * explicites du texte d'aujourd'hui. Nul pour le tag déjà actuel et pour tout objet sans la marque ItemTagType
     * (Nametag du jeu, d'un autre plugin). Un nom donné par le joueur à son tag (enclume) est gardé.
     */
    private ItemStack tagActuel(ItemStack objet) {
        if (!isTag(objet)) {
            return null;
        }
        Component nom = objet.getItemMeta().displayName();
        String nomDuTag = ChatColor.stripColor(color(config.getString("tag.nom", "")));
        boolean renomme = nom != null && !PlainTextComponentSerializer.plainText().serialize(nom).equals(nomDuTag);
        ItemStack actuel = createTag(objet.getAmount(), renomme ? nom : null);
        return actuel.isSimilar(objet) ? null : actuel;
    }

    boolean isTag(ItemStack item) {
        // Le matériau d'abord : la lecture NBT n'est faite que pour un Nametag (ceux d'ItemTags sont des NAME_TAG)
        if (item == null || (item.getType() != Material.NAME_TAG && item.getType() != settings.tagMaterial()) || !item.hasItemMeta()) {
            return false;
        }
        return NBT.get(item, nbt -> {
            return NAME_TAG.equals(nbt.getString(NBT_KEY));
        });
    }

    // ------------------------------------------------------------------ commande (SHCrates : shitemtags give %player_name% itemnametag 1)

    /** Sous-commandes que l'expéditeur a le droit d'utiliser, avec leur forme d'usage. */
    private List<String> allowedSubcommands(CommandSender sender) {
        List<String> allowed = new ArrayList<>();
        if (sender.hasPermission(PERM_GIVE)) {
            allowed.add("give <joueur> itemnametag [nombre]");
        }
        if (sender.hasPermission(PERM_GIVEALL)) {
            allowed.add("giveall itemnametag [nombre]");
        }
        if (sender.hasPermission(PERM_RELOAD)) {
            allowed.add("reload");
        }
        return allowed;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        List<String> allowed = allowedSubcommands(sender);
        if (allowed.isEmpty()) {
            msg(sender, "pas-de-permission");
            return true;
        }
        String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        if (sub.equals("reload") && sender.hasPermission(PERM_RELOAD)) {
            String[] error = reload();
            if (error != null) {
                msg(sender, "reload-failed", "%file%", error[0], "%error%", error[1]);
            } else {
                msg(sender, "recharge");
            }
            return true;
        }
        boolean all = sub.equals("giveall");
        int typeIndex = all ? 1 : 2;
        if ((!all && !sub.equals("give")) || !sender.hasPermission(all ? PERM_GIVEALL : PERM_GIVE) || args.length <= typeIndex) {
            msg(sender, "usage", "%subs%", String.join(" &7|&e /shitemtags ", allowed));
            return true;
        }
        if (!args[typeIndex].equalsIgnoreCase("itemnametag") && !args[typeIndex].equalsIgnoreCase(NAME_TAG)) {
            msg(sender, "type-invalide");
            return true;
        }
        int amount = 1;
        if (args.length > typeIndex + 1) {
            try {
                amount = Integer.parseInt(args[typeIndex + 1]);
            } catch (NumberFormatException e) {
                msg(sender, "pas-un-nombre", "%value%", args[typeIndex + 1]);
                return true;
            }
        }
        if (all) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                give(player, createTag(amount));
            }
            log("dons", "journal.donne-a-tous", "%source%", sender.getName(), "%nombre%", String.valueOf(amount),
                "%joueurs%", String.valueOf(Bukkit.getOnlinePlayers().size()));
            msg(sender, "donne-a-tous", "%amount%", String.valueOf(amount));
            return true;
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            msg(sender, "joueur-hors-ligne", "%value%", args[1]);
            return true;
        }
        give(target, createTag(amount));
        log("dons", "journal.donne", "%source%", sender.getName(), "%nombre%", String.valueOf(amount), "%joueur%", target.getName());
        if (sender instanceof Player) {
            msg(sender, "donne", "%amount%", String.valueOf(amount), "%player%", target.getName());
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> subs = new ArrayList<>();
            if (sender.hasPermission(PERM_GIVE)) {
                subs.add("give");
            }
            if (sender.hasPermission(PERM_GIVEALL)) {
                subs.add("giveall");
            }
            if (sender.hasPermission(PERM_RELOAD)) {
                subs.add("reload");
            }
            return StringUtil.copyPartialMatches(args[0], subs, new ArrayList<>());
        }
        boolean all = args[0].equalsIgnoreCase("giveall");
        if (!(all ? sender.hasPermission(PERM_GIVEALL) : args[0].equalsIgnoreCase("give") && sender.hasPermission(PERM_GIVE))) {
            return List.of();
        }
        if ((all && args.length == 2) || (!all && args.length == 3)) {
            return StringUtil.copyPartialMatches(args[args.length - 1], List.of("itemnametag"), new ArrayList<>());
        }
        return !all && args.length == 2 ? null : List.of();
    }

    // ------------------------------------------------------------------ configuration et messages

    /**
     * Les textes étaient dans la section messages: de config.yml. Au premier démarrage sans messages.yml, le fichier
     * est créé avec les textes de ce serveur, complétés par les valeurs du jar. La section de config.yml n'est plus
     * lue ensuite. usage change de forme (sous-commandes permises) : il vient toujours du jar.
     */
    private void migrateMessages() {
        File file = new File(getDataFolder(), "messages.yml");
        if (file.exists()) {
            return;
        }
        YamlConfiguration created = defaultMessages();
        ConfigurationSection old = config.getConfigurationSection("messages");
        if (old != null) {
            for (String key : old.getKeys(false)) {
                if (!key.equals("usage") && old.isString(key)) {
                    created.set(key, old.getString(key));
                }
            }
        }
        try {
            getDataFolder().mkdirs();
            created.save(file);
        } catch (IOException e) {
            getLogger().warning("messages.yml non créé : " + e.getMessage());
        }
    }

    private YamlConfiguration defaultMessages() {
        return jarFile("messages.yml");
    }

    /** Copie du jar d'un fichier de configuration. */
    private YamlConfiguration jarFile(String name) {
        try (InputStream in = getResource(name)) {
            if (in != null) {
                return YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            getLogger().warning(name + " du jar illisible : " + e.getMessage());
        }
        return new YamlConfiguration();
    }

    /** messages.yml du serveur, complété des textes nouveaux du jar ; les clés absentes retombent sur le texte du jar. */
    private YamlConfiguration readMessages() throws IOException, InvalidConfigurationException {
        return FichierConfig.charger(this, "messages.yml");
    }

    /** config.yml du serveur, complété des options nouvelles du jar ; les clés absentes prennent la valeur du jar. */
    private YamlConfiguration readConfig() throws IOException, InvalidConfigurationException {
        return FichierConfig.charger(this, "config.yml", CONTENT);
    }

    private static String firstLine(Exception e) {
        // FichierConfig ajoute le nom du fichier au message : la cause garde celui de l'analyseur seul
        Throwable cause = e instanceof InvalidConfigurationException && e.getCause() instanceof InvalidConfigurationException
            ? e.getCause() : e;
        String text = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        int end = text.indexOf('\n');
        return (end < 0 ? text : text.substring(0, end)).trim();
    }

    /**
     * Relit config.yml et messages.yml. Si l'un des deux a une erreur de syntaxe, rien n'est appliqué : renvoie le
     * fichier et la première ligne de l'erreur, null quand tout est rechargé. Un dialogue déjà ouvert garde son item.
     */
    private String[] reload() {
        YamlConfiguration newConfig;
        try {
            newConfig = readConfig();
        } catch (IOException | InvalidConfigurationException e) {
            return new String[]{"config.yml", firstLine(e)};
        }
        YamlConfiguration newMessages;
        try {
            newMessages = readMessages();
        } catch (IOException | InvalidConfigurationException e) {
            return new String[]{"messages.yml", firstLine(e)};
        }
        config = newConfig;
        messages = newMessages;
        settings = readSettings(config);
        blindness.setEnabled(config.getBoolean("aveugler-pendant-dialogues", true));
        if (!materiauxDuTag().equals(materiauxConvertis)) {
            demarrerConversion();
        }
        return null;
    }

    // ------------------------------------------------------------------ utilitaires

    /**
     * Ligne de journal SHLogs : fichier lu dans config.yml › journal (vide = pas de ligne), texte dans messages.yml › journal,
     * sans codes couleur.
     */
    void log(String fileKey, String messageKey, String... replacements) {
        // un seul argument : lit aussi la valeur du jar quand la section manque (config d'avant le journal)
        String file = config.getString("journal." + fileKey);
        // couleurs retirées du texte avant les variables : un nom en codes & (%code%) reste lisible
        String text = ChatColor.stripColor(color(raw(messageKey)));
        if (file == null || file.isEmpty() || text.isEmpty()) {
            return;
        }
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            text = text.replace(replacements[i], replacements[i + 1]);
        }
        ActionLog.write(this, file, text);
    }

    /** Son de config.yml › sons, entendu par ce joueur seul. Son vide ou none : silence. */
    void son(Player player, String key) {
        ConfigurationSection section = config.getConfigurationSection("sons." + key);
        if (section == null) {
            return;
        }
        String raw = section.getString("son", "").trim();
        if (raw.isEmpty() || raw.equalsIgnoreCase("none")) {
            return;
        }
        // Identifiant du jeu (minecraft:entity.villager.no) ou ancien nom (ENTITY_VILLAGER_NO)
        Sound sound = NomsJeu.son(raw, null, null);
        if (sound == null) {
            getLogger().warning("Son inconnu dans config.yml (sons." + key + ") : " + raw);
            return;
        }
        player.playSound(player.getLocation(), sound, (float) section.getDouble("volume", 1.0), (float) section.getDouble("hauteur", 1.0));
    }

    /** Donne l'objet comme /give : si l'inventaire est plein, le reste est posé sur le joueur, à son nom. */
    void give(Player player, ItemStack item) {
        Dons.donner(player, item);
    }

    /** Texte brut d'un message (codes & non traduits), vide s'il manque. */
    String raw(String key) {
        // La forme à un argument de getString lit aussi les valeurs par défaut du jar
        String message = messages.getString(key);
        return message == null ? "" : message;
    }

    /** Message sur plusieurs lignes : liste YAML ou texte avec \n. */
    List<String> rawList(String key) {
        if (messages.isList(key)) {
            return messages.getStringList(key);
        }
        String message = raw(key);
        return message.isEmpty() ? List.of() : List.of(message.split("\n"));
    }

    void msg(CommandSender sender, String key, String... replacements) {
        String message = raw(key);
        if (message.isEmpty()) {
            return;
        }
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            message = message.replace(replacements[i], replacements[i + 1]);
        }
        for (String line : message.split("\n")) {
            sender.sendMessage(color(line));
        }
    }

    /**
     * Codes &amp; classiques et couleurs hexadécimales &amp;#rrggbb.
     */
    static String color(String text) {
        Matcher m = HEX.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(net.md_5.bungee.api.ChatColor.of("#" + m.group(1)).toString()));
        }
        m.appendTail(sb);
        return ChatColor.translateAlternateColorCodes('&', sb.toString());
    }
}
