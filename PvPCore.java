package de.pvpcore;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

public class PvPCore extends JavaPlugin implements Listener {

    enum Mode { LOBBY, FFA, DUEL, TEAM, BOT }

    private static final String DEFAULT_KIT = "sword";
    private static final List<String> SPAWN_KEYS = List.of("lobby", "ffa", "duel1", "duel2", "red", "blue");
    /** Bloecke, die Spieler im Kampf setzen duerfen (werden nach kurzer Zeit entfernt). */
    private static boolean isTemp(Material m) {
        return m == Material.OBSIDIAN || m == Material.COBWEB || m == Material.RESPAWN_ANCHOR
                || m == Material.GLOWSTONE || Tag.PLANKS.isTagged(m);
    }

    private final Map<UUID, Mode> modes = new HashMap<>();
    private final Map<UUID, String> kits = new HashMap<>();
    private final Map<UUID, Integer> streaks = new HashMap<>();
    private final Set<Block> tempBlocks = new HashSet<>();

    // Bot-Duelle
    private final Map<UUID, BotAI> bots = new HashMap<>();           // Spieler -> Bot-Kampf
    private final Map<UUID, UUID> botOwner = new HashMap<>();        // Bot-Entity -> Spieler
    private final Map<UUID, BotSettings> botSettings = new HashMap<>();

    // Duell
    private final Deque<UUID> duelQueue = new ArrayDeque<>();
    private final Map<UUID, Challenge> challenges = new HashMap<>(); // Ziel -> Herausforderung
    private UUID duelA;
    private UUID duelB;
    private String duelKit = DEFAULT_KIT;

    // Team
    private final Map<UUID, String> teams = new HashMap<>(); // "red" / "blue"
    private boolean teamRunning;
    private int redScore;
    private int blueScore;

    // Party
    private final Map<UUID, Party> parties = new HashMap<>();   // Mitglied -> Party
    private final Map<UUID, UUID> partyInvites = new HashMap<>(); // Eingeladener -> Party-Leader

    private Stats stats;

    private record Challenge(UUID from, String kit, long expires) {}


    private static final class Party {
        UUID leader;
        final Set<UUID> members = new LinkedHashSet<>();

        Party(UUID leader) {
            this.leader = leader;
            this.members.add(leader);
        }
    }

    // ------------------------------------------------------------------ Lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        stats = new Stats(this);
        getServer().getPluginManager().registerEvents(this, this);
        for (String cmd : List.of("ffa", "duel", "team", "lobby", "kit", "stats", "party", "bot", "botmenu", "pvp")) {
            Objects.requireNonNull(getCommand(cmd)).setExecutor(this);
        }
        for (Player p : Bukkit.getOnlinePlayers()) {
            toLobby(p);
        }
    }

    @Override
    public void onDisable() {
        for (UUID owner : new ArrayList<>(bots.keySet())) {
            endBot(owner);
        }
        for (Block b : new ArrayList<>(tempBlocks)) {
            b.setType(Material.AIR);
        }
        tempBlocks.clear();
        if (stats != null) stats.save();
    }

    // ------------------------------------------------------------------ Helfer

    private Mode mode(Player p) {
        return modes.getOrDefault(p.getUniqueId(), Mode.LOBBY);
    }

    private Location spawn(String key) {
        return getConfig().getLocation("spawns." + key);
    }

    private void tellMode(Mode m, String msg) {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (mode(p) == m) p.sendMessage(msg);
        }
    }

    private void reset(Player p) {
        p.getInventory().clear();
        var maxHp = p.getAttribute(Attribute.MAX_HEALTH);
        if (maxHp != null) maxHp.setBaseValue(20.0);
        p.setHealth(20.0);
        p.setFoodLevel(20);
        p.setSaturation(20f);
        p.setFireTicks(0);
        p.setFallDistance(0f);
        for (PotionEffect ef : new ArrayList<>(p.getActivePotionEffects())) {
            p.removePotionEffect(ef.getType());
        }
        p.setGameMode(GameMode.SURVIVAL);
    }

    private void giveKit(Player p) {
        String kit = (mode(p) == Mode.DUEL)
                ? duelKit
                : kits.getOrDefault(p.getUniqueId(), DEFAULT_KIT);
        Kits.give(p, kit);
    }

    private void teleportToLobbySpawn(Player p) {
        Location l = spawn("lobby");
        p.teleport(l != null ? l : p.getWorld().getSpawnLocation());
    }

    /** Faerbt den Namen im Team-Modus (null = Farbe entfernen). */
    private void setNameColor(Player p, String team) {
        Scoreboard sb = Objects.requireNonNull(Bukkit.getScoreboardManager()).getMainScoreboard();
        for (String n : List.of("pvp_red", "pvp_blue")) {
            Team t = sb.getTeam(n);
            if (t != null) t.removeEntry(p.getName());
        }
        if (team == null) return;
        String n = "pvp_" + team;
        Team t = sb.getTeam(n);
        if (t == null) {
            t = sb.registerNewTeam(n);
            t.color("red".equals(team) ? NamedTextColor.RED : NamedTextColor.BLUE);
        }
        t.addEntry(p.getName());
    }

    /** Verlaesst den aktuellen Modus (Queue, Duell, Team), ohne zu teleportieren. */
    private void leaveCurrent(Player p) {
        UUID id = p.getUniqueId();
        duelQueue.remove(id);
        endBot(id);

        if (id.equals(duelA) || id.equals(duelB)) {
            UUID otherId = id.equals(duelA) ? duelB : duelA;
            duelA = null;
            duelB = null;
            Player other = otherId == null ? null : Bukkit.getPlayer(otherId);
            if (other != null) {
                other.sendMessage("§aDein Gegner hat das Duell verlassen - du gewinnst!");
                toLobby(other);
            }
            tryStartDuel();
        }

        if (teams.remove(id) != null) {
            setNameColor(p, null);
            checkTeamEmpty();
        }
        modes.put(id, Mode.LOBBY);
        streaks.remove(id);
    }

    private void toLobby(Player p) {
        leaveCurrent(p);
        reset(p);
        teleportToLobbySpawn(p);
    }

    // ------------------------------------------------------------------ FFA

    private void joinFfa(Player p) {
        Location s = spawn("ffa");
        if (s == null) {
            p.sendMessage("§cFFA-Spawn fehlt. Admin: /pvp setspawn ffa");
            return;
        }
        if (mode(p) == Mode.FFA) {
            p.sendMessage("§cDu bist schon in der FFA-Arena.");
            return;
        }
        leaveCurrent(p);
        modes.put(p.getUniqueId(), Mode.FFA);
        reset(p);
        p.teleport(s);
        giveKit(p);
        p.sendMessage("§aFFA betreten! Kit: §e" + kits.getOrDefault(p.getUniqueId(), DEFAULT_KIT)
                + " §7(/kit zum Wechseln, /lobby zum Verlassen)");
    }

    // ------------------------------------------------------------------ Duell

    private void joinDuelQueue(Player p) {
        UUID id = p.getUniqueId();
        if (duelQueue.contains(id) || id.equals(duelA) || id.equals(duelB)) {
            p.sendMessage("§cDu bist schon in der Warteschlange oder im Duell.");
            return;
        }
        toLobby(p);
        duelQueue.add(id);
        p.sendMessage("§eDu bist in der Duell-Warteschlange... (/duel leave zum Abbrechen)");
        tryStartDuel();
    }

    private boolean arenaReady(Player notify) {
        if (spawn("duel1") == null || spawn("duel2") == null) {
            if (notify != null) notify.sendMessage("§cDuell-Arena fehlt. Admin: /pvp setspawn duel1 und duel2");
            return false;
        }
        return true;
    }

    private void tryStartDuel() {
        if (duelA != null || !bots.isEmpty()) return;
        duelQueue.removeIf(u -> Bukkit.getPlayer(u) == null);
        if (duelQueue.size() < 2) return;

        if (!arenaReady(null)) {
            for (UUID u : duelQueue) {
                Player q = Bukkit.getPlayer(u);
                if (q != null) q.sendMessage("§cDuell-Arena fehlt. Admin: /pvp setspawn duel1 und duel2");
            }
            duelQueue.clear();
            return;
        }

        Player a = Bukkit.getPlayer(Objects.requireNonNull(duelQueue.poll()));
        Player b = Bukkit.getPlayer(Objects.requireNonNull(duelQueue.poll()));
        if (a == null || b == null) return;
        beginDuel(a, b, kits.getOrDefault(a.getUniqueId(), DEFAULT_KIT));
    }

    private void beginDuel(Player a, Player b, String kit) {
        duelA = a.getUniqueId();
        duelB = b.getUniqueId();
        duelKit = kit;
        startDuelFor(a, spawn("duel1"), b.getName());
        startDuelFor(b, spawn("duel2"), a.getName());
    }

    private void startDuelFor(Player p, Location s, String opponent) {
        modes.put(p.getUniqueId(), Mode.DUEL);
        reset(p);
        p.teleport(s);
        giveKit(p);
        p.sendMessage("§6Duell gegen §e" + opponent + "§6 (Kit: §e" + duelKit + "§6) - viel Erfolg!");
    }

    private void challenge(Player p, String targetName) {
        Player t = Bukkit.getPlayerExact(targetName);
        if (t == null || t == p) {
            p.sendMessage("§cSpieler nicht gefunden.");
            return;
        }
        String kit = kits.getOrDefault(p.getUniqueId(), DEFAULT_KIT);
        challenges.put(t.getUniqueId(), new Challenge(p.getUniqueId(), kit, System.currentTimeMillis() + 30_000L));
        p.sendMessage("§aHerausforderung an §e" + t.getName() + " §agesendet (Kit: §e" + kit + "§a).");
        t.sendMessage("§e" + p.getName() + " §6fordert dich zum Duell heraus (Kit: §e" + kit
                + "§6). Annehmen: §a/duel accept §7(30 Sekunden)");
    }

    private void acceptDuel(Player p) {
        Challenge c = challenges.remove(p.getUniqueId());
        if (c == null || c.expires() < System.currentTimeMillis()) {
            p.sendMessage("§cKeine offene Herausforderung.");
            return;
        }
        Player from = Bukkit.getPlayer(c.from());
        if (from == null) {
            p.sendMessage("§cDer Herausforderer ist nicht mehr online.");
            return;
        }
        if (!arenaReady(p)) return;
        if (duelA != null || !bots.isEmpty()) {
            p.sendMessage("§cDie Arena ist gerade belegt. Versuch es gleich nochmal.");
            challenges.put(p.getUniqueId(), c);
            return;
        }
        toLobby(from);
        toLobby(p);
        beginDuel(from, p, c.kit());
    }

    // ------------------------------------------------------------------ Team

    private int teamCount(String team) {
        int n = 0;
        for (String t : teams.values()) {
            if (t.equals(team)) n++;
        }
        return n;
    }

    /** forced: bestimmtes Team erzwingen (fuer Party-Mitglieder), sonst automatisch ausgleichen. */
    private void joinTeam(Player p, String forced) {
        if (mode(p) == Mode.TEAM) {
            p.sendMessage("§cDu bist schon im Team-Modus.");
            return;
        }
        if (spawn("red") == null || spawn("blue") == null) {
            p.sendMessage("§cTeam-Spawns fehlen. Admin: /pvp setspawn red und blue");
            return;
        }
        leaveCurrent(p);
        String team = forced != null ? forced : (teamCount("red") <= teamCount("blue") ? "red" : "blue");
        teams.put(p.getUniqueId(), team);
        modes.put(p.getUniqueId(), Mode.TEAM);
        setNameColor(p, team);
        reset(p);
        p.teleport(spawn(team));
        giveKit(p);
        p.sendMessage("§aDu bist in Team " + ("red".equals(team) ? "§cROT" : "§9BLAU")
                + "§a. (/lobby zum Verlassen)");

        if (!teamRunning && teamCount("red") > 0 && teamCount("blue") > 0) {
            startTeamRound();
        } else if (!teamRunning) {
            p.sendMessage("§7Warte auf Spieler im anderen Team...");
        }
    }

    private void startTeamRound() {
        teamRunning = true;
        redScore = 0;
        blueScore = 0;
        tellMode(Mode.TEAM, "§6Runde startet! Erstes Team mit §e" + target() + " §6Kills gewinnt.");
    }

    private int target() {
        return getConfig().getInt("team-target", 10);
    }

    private void checkTeamEmpty() {
        if (teamRunning && (teamCount("red") == 0 || teamCount("blue") == 0)) {
            endTeamRound(null);
        }
    }

    private void endTeamRound(String winner) {
        if (!teamRunning) return;
        teamRunning = false;
        String text = winner == null ? "§7Runde abgebrochen."
                : "§6Team " + ("red".equals(winner) ? "§cROT" : "§9BLAU") + " §6gewinnt " + redScore + " : " + blueScore + "!";
        List<UUID> members = new ArrayList<>(teams.keySet());
        redScore = 0;
        blueScore = 0;
        for (UUID id : members) {
            Player m = Bukkit.getPlayer(id);
            if (m != null) {
                m.sendMessage(text);
                toLobby(m);
            }
        }
    }

    // ------------------------------------------------------------------ Party

    private void partyMsg(Party party, String msg) {
        for (UUID id : party.members) {
            Player m = Bukkit.getPlayer(id);
            if (m != null) m.sendMessage(msg);
        }
    }

    private void leaveParty(Player p) {
        UUID id = p.getUniqueId();
        Party party = parties.remove(id);
        if (party == null) return;
        party.members.remove(id);
        if (party.members.size() <= 1) {
            for (UUID m : party.members) {
                parties.remove(m);
                Player mp = Bukkit.getPlayer(m);
                if (mp != null) mp.sendMessage("§7Die Party wurde aufgeloest.");
            }
            return;
        }
        if (party.leader.equals(id)) party.leader = party.members.iterator().next();
        partyMsg(party, "§e" + p.getName() + " §7hat die Party verlassen.");
    }

    private void partyCommand(Player p, String[] a) {
        UUID id = p.getUniqueId();
        Party party = parties.get(id);
        String sub = a.length > 0 ? a[0].toLowerCase() : "";

        switch (sub) {
            case "create" -> {
                if (party != null) {
                    p.sendMessage("§cDu bist schon in einer Party.");
                } else {
                    parties.put(id, new Party(id));
                    p.sendMessage("§aParty erstellt! Einladen mit §e/party invite <Name>");
                }
            }
            case "invite" -> {
                if (party == null || !party.leader.equals(id)) {
                    p.sendMessage("§cNur der Party-Leader kann einladen (erst /party create).");
                    return;
                }
                Player t = a.length > 1 ? Bukkit.getPlayerExact(a[1]) : null;
                if (t == null || t == p) {
                    p.sendMessage("§cSpieler nicht gefunden.");
                } else if (parties.containsKey(t.getUniqueId())) {
                    p.sendMessage("§c" + t.getName() + " ist schon in einer Party.");
                } else {
                    partyInvites.put(t.getUniqueId(), id);
                    p.sendMessage("§aEinladung an §e" + t.getName() + " §agesendet.");
                    t.sendMessage("§e" + p.getName() + " §6lädt dich in seine Party ein. Annehmen: §a/party accept");
                }
            }
            case "accept" -> {
                UUID leaderId = partyInvites.remove(id);
                Party target = leaderId == null ? null : parties.get(leaderId);
                if (target == null) {
                    p.sendMessage("§cKeine gueltige Einladung.");
                } else if (party != null) {
                    p.sendMessage("§cDu bist schon in einer Party.");
                } else {
                    target.members.add(id);
                    parties.put(id, target);
                    partyMsg(target, "§e" + p.getName() + " §7ist der Party beigetreten.");
                }
            }
            case "leave" -> {
                if (party == null) p.sendMessage("§cDu bist in keiner Party.");
                else {
                    leaveParty(p);
                    p.sendMessage("§7Du hast die Party verlassen.");
                }
            }
            case "kick" -> {
                if (party == null || !party.leader.equals(id)) {
                    p.sendMessage("§cNur der Party-Leader kann kicken.");
                    return;
                }
                Player t = a.length > 1 ? Bukkit.getPlayerExact(a[1]) : null;
                if (t == null || t == p || !party.members.contains(t.getUniqueId())) {
                    p.sendMessage("§cSpieler ist nicht in deiner Party.");
                } else {
                    t.sendMessage("§cDu wurdest aus der Party geworfen.");
                    leaveParty(t);
                }
            }
            case "list" -> {
                if (party == null) {
                    p.sendMessage("§cDu bist in keiner Party.");
                    return;
                }
                List<String> names = new ArrayList<>();
                for (UUID m : party.members) {
                    Player mp = Bukkit.getPlayer(m);
                    String n = mp != null ? mp.getName() : "offline";
                    names.add(m.equals(party.leader) ? n + " (Leader)" : n);
                }
                p.sendMessage("§6Party: §f" + String.join(", ", names));
            }
            default -> p.sendMessage("§eParty: /party create | invite <Name> | accept | leave | kick <Name> | list");
        }
    }

    // ------------------------------------------------------------------ Bots

    BotSettings settings(Player p) {
        return botSettings.computeIfAbsent(p.getUniqueId(), k -> new BotSettings());
    }

    BotAI botSession(Player p) {
        return bots.get(p.getUniqueId());
    }

    String kitOf(Player p) {
        return kits.getOrDefault(p.getUniqueId(), DEFAULT_KIT);
    }

    void setKit(Player p, String kit) {
        kits.put(p.getUniqueId(), kit);
    }

    void botSettingsChanged(Player p) {
        BotAI ai = bots.get(p.getUniqueId());
        if (ai != null) ai.refresh();
    }

    void toggleBotFight(Player p) {
        if (bots.containsKey(p.getUniqueId())) toLobby(p);
        else startBot(p);
    }

    private String parseDifficulty(String in) {
        return switch (in.toLowerCase()) {
            case "easy", "leicht" -> "easy";
            case "medium", "mittel" -> "medium";
            case "hard", "schwer" -> "hard";
            case "veryhard", "sehrschwer" -> "veryhard";
            case "ultra", "ultraschwer" -> "ultra";
            default -> null;
        };
    }

    private void startBot(Player p) {
        UUID id = p.getUniqueId();
        BotSettings cfg = settings(p);
        if (bots.containsKey(id)) {
            p.sendMessage("§cDu kaempfst schon gegen einen Bot (/bot leave zum Beenden).");
            return;
        }
        if (!arenaReady(p)) return;
        if (duelA != null || !bots.isEmpty()) {
            p.sendMessage("§cDie Arena ist gerade belegt. Versuch es gleich nochmal.");
            return;
        }
        toLobby(p);
        modes.put(id, Mode.BOT);
        reset(p);
        p.teleport(spawn("duel1"));
        giveKit(p);

        BotAI ai = new BotAI(this, p, cfg, kitOf(p), spawn("duel2"));
        if (!ai.m.isValid()) {
            p.sendMessage("§cBot konnte nicht spawnen (Server-Schwierigkeit darf nicht Peaceful sein).");
            ai.stop();
            toLobby(p);
            return;
        }
        bots.put(id, ai);
        botOwner.put(ai.m.getUniqueId(), id);

        if (cfg.handicap != 0) {
            int h = new Random().nextInt(BotAI.HANDICAPS.length);
            if (cfg.handicap == 1) {
                BotAI.applyPlayerHandicap(p, h);
                p.sendMessage("§dHandicap für dich: §e" + BotAI.HANDICAPS[h]);
            } else {
                ai.applyBotHandicap(h);
                p.sendMessage("§dHandicap für den Bot: §e" + BotAI.HANDICAPS[h]);
            }
        }
        ai.start();
        p.sendMessage("§6Bot-Duell gegen §cBot " + ai.tierName + " §6(Kit: §e" + kitOf(p)
                + "§6, Stil: §e" + cfg.style.label + "§6). §7Einstellungen: /botmenu");
    }

    /** Beendet einen Bot-Kampf (entfernt den Bot, gibt die Arena frei). Teleportiert nicht. */
    private void endBot(UUID ownerId) {
        BotAI ai = bots.remove(ownerId);
        if (ai == null) return;
        botOwner.remove(ai.m.getUniqueId());
        ai.stop();
        tryStartDuel();
    }

    // ------------------------------------------------------------------ Events

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        toLobby(e.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        leaveCurrent(p);
        leaveParty(p);
        partyInvites.remove(p.getUniqueId());
        challenges.remove(p.getUniqueId());
        modes.remove(p.getUniqueId());
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Player v = e.getEntity();
        Player k = v.getKiller();
        Mode m = mode(v);

        e.deathMessage(null);
        e.getDrops().clear();
        e.setDroppedExp(0);

        if (m != Mode.LOBBY && m != Mode.BOT) {
            stats.addDeath(v);
            if (k != null && k != v && mode(k) == m) {
                stats.addKill(k);
            }
        }

        switch (m) {
            case FFA -> {
                streaks.remove(v.getUniqueId());
                if (k != null && k != v && mode(k) == Mode.FFA) {
                    int s = streaks.merge(k.getUniqueId(), 1, Integer::sum);
                    k.setHealth(20.0);
                    k.getInventory().addItem(new ItemStack(Material.GOLDEN_APPLE));
                    k.sendMessage("§a+1 Kill §7(Streak: " + s + ")");
                    v.sendMessage("§cDu wurdest von §e" + k.getName() + " §cgetoetet.");
                    if (s % 5 == 0) {
                        tellMode(Mode.FFA, "§6" + k.getName() + " §ehat eine " + s + "er Killstreak!");
                    }
                }
            }
            case DUEL -> {
                UUID vid = v.getUniqueId();
                if (vid.equals(duelA) || vid.equals(duelB)) {
                    UUID wid = vid.equals(duelA) ? duelB : duelA;
                    UUID capA = duelA;
                    UUID capB = duelB;
                    modes.put(vid, Mode.LOBBY); // Verlierer respawnt in der Lobby
                    Player w = wid == null ? null : Bukkit.getPlayer(wid);
                    if (w != null) {
                        w.sendMessage("§aDu hast das Duell gegen §e" + v.getName() + " §agewonnen!");
                        v.sendMessage("§cDu hast das Duell gegen §e" + w.getName() + " §cverloren.");
                    }
                    Bukkit.getScheduler().runTaskLater(this, () -> {
                        if (Objects.equals(duelA, capA) && Objects.equals(duelB, capB)) {
                            duelA = null;
                            duelB = null;
                            Player winner = wid == null ? null : Bukkit.getPlayer(wid);
                            if (winner != null) toLobby(winner);
                            tryStartDuel();
                        }
                    }, 60L);
                }
            }
            case TEAM -> {
                if (teamRunning && k != null && k != v) {
                    String kt = teams.get(k.getUniqueId());
                    String vt = teams.get(v.getUniqueId());
                    if (kt != null && vt != null && !kt.equals(vt)) {
                        int score = "red".equals(kt) ? ++redScore : ++blueScore;
                        tellMode(Mode.TEAM, "§cRot " + redScore + " §7: §9" + blueScore + " Blau");
                        if (score >= target()) {
                            Bukkit.getScheduler().runTaskLater(this, () -> endTeamRound(kt), 20L);
                        }
                    }
                }
            }
            case BOT -> {
                modes.put(v.getUniqueId(), Mode.LOBBY); // respawnt in der Lobby
                v.sendMessage("§cDer Bot hat gewonnen. Versuch es nochmal!");
                endBot(v.getUniqueId());
            }
            default -> { }
        }

        // Auto-Respawn im naechsten Tick
        Bukkit.getScheduler().runTask(this, () -> {
            if (v.isOnline() && v.isDead()) v.spigot().respawn();
        });
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        Location l;
        switch (mode(p)) {
            case FFA -> l = spawn("ffa");
            case TEAM -> l = spawn(teams.getOrDefault(p.getUniqueId(), "red"));
            default -> l = spawn("lobby");
        }
        if (l == null) l = p.getWorld().getSpawnLocation();
        e.setRespawnLocation(l);

        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!p.isOnline()) return;
            reset(p);
            Mode m = mode(p);
            if (m == Mode.FFA || m == Mode.TEAM) giveKit(p);
        }, 2L);
    }

    @EventHandler
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Mode m = mode(p);
        if (m == Mode.LOBBY) {
            e.setCancelled(true);
            if (e.getCause() == DamageCause.VOID) teleportToLobbySpawn(p);
        } else if (m == Mode.TEAM && !teamRunning) {
            e.setCancelled(true);
        }
    }

    private Player attacker(Entity damager) {
        if (damager instanceof Player d) return d;
        if (damager instanceof Projectile pr && pr.getShooter() instanceof Player sh) return sh;
        return null;
    }

    @EventHandler(ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getEntity() instanceof Player v)) return;

        UUID bo = botOwner.get(e.getDamager().getUniqueId());
        if (bo != null && !bo.equals(v.getUniqueId())) {
            e.setCancelled(true); // Bots greifen nur ihren Spieler an
            return;
        }

        Player a = attacker(e.getDamager());
        if (a == null || a == v) return;

        if (mode(a) != mode(v)) {
            e.setCancelled(true);
            return;
        }
        Party pa = parties.get(a.getUniqueId());
        if (pa != null && pa == parties.get(v.getUniqueId())) {
            e.setCancelled(true); // kein Friendly Fire in der Party
            return;
        }
        if (mode(v) == Mode.TEAM) {
            String t1 = teams.get(a.getUniqueId());
            String t2 = teams.get(v.getUniqueId());
            if (t1 != null && t1.equals(t2)) e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onHitBot(EntityDamageByEntityEvent e) {
        UUID owner = botOwner.get(e.getEntity().getUniqueId());
        if (owner == null) return;
        Player a = attacker(e.getDamager());
        if (a != null && !a.getUniqueId().equals(owner)) e.setCancelled(true);
    }

    @EventHandler
    public void onBotDeath(EntityDeathEvent e) {
        UUID botId = e.getEntity().getUniqueId();
        UUID ownerId = botOwner.get(botId);
        if (ownerId == null) return;
        e.getDrops().clear();
        e.setDroppedExp(0);

        BotAI ai = bots.get(ownerId);
        Player owner = Bukkit.getPlayer(ownerId);
        if (owner != null) {
            owner.sendMessage("§aDu hast den Bot (" + (ai != null ? ai.tierName : "?") + ") besiegt!");
        }
        botOwner.remove(botId);
        if (ai != null) ai.cancelTask();

        Bukkit.getScheduler().runTaskLater(this, () -> {
            Player o = Bukkit.getPlayer(ownerId);
            if (o != null && mode(o) == Mode.BOT) toLobby(o);
            else endBot(ownerId);
        }, 60L);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBotDamage(EntityDamageEvent e) {
        UUID owner = botOwner.get(e.getEntity().getUniqueId());
        if (owner == null) return;
        BotAI ai = bots.get(owner);
        if (ai != null) ai.onDamage(e);
    }

    @EventHandler(ignoreCancelled = true)
    public void onResurrect(EntityResurrectEvent e) {
        if (!(e.getEntity() instanceof Player p) || mode(p) != Mode.BOT) return;
        if (!settings(p).playerAutoTotem) return;
        Bukkit.getScheduler().runTaskLater(this, () -> {
            PlayerInventory inv = p.getInventory();
            if (inv.getItemInOffHand().getType() != Material.AIR) return;
            int slot = inv.first(Material.TOTEM_OF_UNDYING);
            if (slot >= 0) {
                inv.setItemInOffHand(inv.getItem(slot));
                inv.setItem(slot, null);
            }
        }, 2L);
    }

    @EventHandler
    public void onMenuClick(InventoryClickEvent e) {
        if (!(e.getInventory().getHolder() instanceof BotMenu menu)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() != e.getInventory()) return;
        menu.click(this, p, e.getSlot());
    }

    @EventHandler
    public void onMenuDrag(InventoryDragEvent e) {
        if (e.getInventory().getHolder() instanceof BotMenu) e.setCancelled(true);
    }

    @EventHandler
    public void onFood(FoodLevelChangeEvent e) {
        e.setCancelled(true);
    }

    @EventHandler
    public void onExplode(EntityExplodeEvent e) {
        e.blockList().clear(); // Crystals & Co. beschaedigen die Karte nicht
    }

    @EventHandler
    public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().clear(); // Respawn Anchors zerstoeren keine Bloecke
    }

    @EventHandler
    public void onPlace(BlockPlaceEvent e) {
        Player p = e.getPlayer();
        if (p.hasPermission("pvpcore.build")) return;
        Block b = e.getBlock();
        if (mode(p) != Mode.LOBBY && isTemp(b.getType())) {
            tempBlocks.add(b);
            long delay = b.getType() == Material.COBWEB ? 160L : 300L;
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (tempBlocks.remove(b)) b.setType(Material.AIR);
            }, delay);
            return;
        }
        e.setCancelled(true);
    }

    @EventHandler
    public void onBreak(BlockBreakEvent e) {
        if (e.getPlayer().hasPermission("pvpcore.build")) return;
        if (tempBlocks.remove(e.getBlock())) {
            e.setDropItems(false);
            return;
        }
        e.setCancelled(true);
    }

    @EventHandler
    public void onBucket(PlayerBucketEmptyEvent e) {
        Player p = e.getPlayer();
        if (p.hasPermission("pvpcore.build")) return;
        if (mode(p) == Mode.LOBBY) {
            e.setCancelled(true);
            return;
        }
        Block b = e.getBlock();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (b.getType() == Material.WATER || b.getType() == Material.LAVA) b.setType(Material.AIR);
        }, 100L);
    }

    @EventHandler
    public void onDrop(PlayerDropItemEvent e) {
        if (!e.getPlayer().hasPermission("pvpcore.build")) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ Befehle

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String name = cmd.getName().toLowerCase();

        if (!(sender instanceof Player p)) {
            sender.sendMessage("Nur ingame nutzbar.");
            return true;
        }

        switch (name) {
            case "ffa" -> {
                Party party = parties.get(p.getUniqueId());
                if (party != null && party.leader.equals(p.getUniqueId())) {
                    for (UUID m : party.members) {
                        Player mp = Bukkit.getPlayer(m);
                        if (mp != null) joinFfa(mp);
                    }
                } else {
                    joinFfa(p);
                }
            }
            case "duel" -> {
                if (args.length == 0) joinDuelQueue(p);
                else if (args[0].equalsIgnoreCase("leave")) toLobby(p);
                else if (args[0].equalsIgnoreCase("accept")) acceptDuel(p);
                else challenge(p, args[0]);
            }
            case "team" -> {
                if (args.length > 0 && args[0].equalsIgnoreCase("leave")) {
                    toLobby(p);
                } else {
                    Party party = parties.get(p.getUniqueId());
                    joinTeam(p, null);
                    if (party != null && party.leader.equals(p.getUniqueId()) && mode(p) == Mode.TEAM) {
                        String team = teams.get(p.getUniqueId());
                        for (UUID m : party.members) {
                            Player mp = Bukkit.getPlayer(m);
                            if (mp != null && mp != p) joinTeam(mp, team); // ganze Party im selben Team
                        }
                    }
                }
            }
            case "lobby" -> toLobby(p);
            case "kit" -> kitCommand(p, args);
            case "stats" -> statsCommand(p, args);
            case "bot", "botmenu" -> {
                boolean isBot = name.equals("bot");
                if (isBot && args.length > 0 && args[0].equalsIgnoreCase("leave")) {
                    if (mode(p) == Mode.BOT) toLobby(p);
                } else {
                    String d = (isBot && args.length > 0) ? parseDifficulty(args[0]) : null;
                    if (isBot && args.length > 0 && d == null) {
                        p.sendMessage("§cStufe: leicht, mittel, schwer, sehrschwer oder ultra.");
                    } else {
                        if (d != null) settings(p).difficulty = d;
                        BotMenu.open(this, p);
                    }
                }
            }
            case "party" -> partyCommand(p, args);
            case "pvp" -> adminCommand(p, args);
            default -> { }
        }
        return true;
    }

    private void kitCommand(Player p, String[] args) {
        if (args.length == 0 || !Kits.NAMES.contains(args[0].toLowerCase())) {
            p.sendMessage("§eKits: " + String.join(", ", Kits.NAMES) + " §7- Nutzung: /kit <name>");
            return;
        }
        kits.put(p.getUniqueId(), args[0].toLowerCase());
        p.sendMessage("§aKit §e" + args[0].toLowerCase() + " §agewaehlt (gilt ab dem naechsten Leben/Match).");
    }

    private void statsCommand(Player p, String[] args) {
        Player t = args.length > 0 ? Bukkit.getPlayerExact(args[0]) : p;
        if (t == null) {
            p.sendMessage("§cSpieler nicht online.");
            return;
        }
        int kills = stats.kills(t.getUniqueId());
        int deaths = stats.deaths(t.getUniqueId());
        double kd = deaths == 0 ? kills : Math.round(kills * 100.0 / deaths) / 100.0;
        p.sendMessage("§6Stats von " + t.getName() + ": §a" + kills + " Kills§7, §c" + deaths + " Tode§7, K/D §e" + kd);
    }

    private void adminCommand(Player p, String[] args) {
        if (!p.hasPermission("pvpcore.admin")) {
            p.sendMessage("§cKeine Berechtigung.");
            return;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("setspawn") && SPAWN_KEYS.contains(args[1].toLowerCase())) {
            String key = args[1].toLowerCase();
            getConfig().set("spawns." + key, p.getLocation());
            saveConfig();
            p.sendMessage("§aSpawn §e" + key + " §agesetzt.");
        } else {
            p.sendMessage("§eNutzung: /pvp setspawn <" + String.join("|", SPAWN_KEYS) + ">");
        }
    }
}
