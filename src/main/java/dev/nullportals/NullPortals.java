package dev.nullportals;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Axis;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Orientable;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.*;

public final class NullPortals extends JavaPlugin implements Listener, TabExecutor {

    /** One physical portal: a 4x5 obsidian frame with a 2x3 interior. (x,y,z) = lowest interior block, min along axis. */
    private static final class Portal {
        final UUID id;
        final UUID world;
        final int x, y, z;
        final Axis axis;
        final UUID owner;
        UUID pair;
        final List<String> saved = new ArrayList<>(); // "x,y,z|blockdata" for restoring on unlink

        Portal(UUID id, UUID world, int x, int y, int z, Axis axis, UUID owner) {
            this.id = id; this.world = world; this.x = x; this.y = y; this.z = z;
            this.axis = axis; this.owner = owner;
        }
    }

    private final Map<UUID, Portal> portals = new HashMap<>();
    private final Map<String, Portal> blockIndex = new HashMap<>(); // every frame + interior block -> portal
    private final Set<UUID> locked = new HashSet<>();               // players that must leave a portal before re-entering
    private File dataFile;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        dataFile = new File(getDataFolder(), "portals.yml");
        load();
        Bukkit.getPluginManager().registerEvents(this, this);
        var cmd = Objects.requireNonNull(getCommand("portal"));
        cmd.setExecutor(this);
        cmd.setTabCompleter(this);

        // Release the "just teleported" lock once the player has stepped out of every portal.
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            locked.removeIf(id -> {
                Player p = Bukkit.getPlayer(id);
                if (p == null) return true;
                Block feet = p.getLocation().getBlock();
                return !isPortalBlock(feet) && !isPortalBlock(feet.getRelative(BlockFace.UP));
            });
        }, 5L, 5L);
    }

    @Override
    public void onDisable() {
        save();
    }

    // ------------------------------------------------------------------ geometry

    private static String key(UUID world, int x, int y, int z) {
        return world + ":" + x + ":" + y + ":" + z;
    }

    private static String key(Block b) {
        return key(b.getWorld().getUID(), b.getX(), b.getY(), b.getZ());
    }

    private boolean isPortalBlock(Block b) {
        return b.getType() == Material.NETHER_PORTAL && blockIndex.containsKey(key(b));
    }

    /** {x, y, z, isInterior(1/0)} for every block of the structure. */
    private static List<int[]> cells(Portal p) {
        List<int[]> out = new ArrayList<>();
        for (int i = -1; i <= 2; i++) {
            for (int j = -1; j <= 3; j++) {
                boolean interior = i >= 0 && i <= 1 && j >= 0 && j <= 2;
                int cx = p.x + (p.axis == Axis.X ? i : 0);
                int cz = p.z + (p.axis == Axis.Z ? i : 0);
                out.add(new int[]{cx, p.y + j, cz, interior ? 1 : 0});
            }
        }
        return out;
    }

    /** The spot in the middle of the portal where the player ends up standing. */
    private Location standSpot(Portal p) {
        World w = Bukkit.getWorld(p.world);
        if (w == null) return null;
        double sx = p.axis == Axis.X ? p.x + 1.0 : p.x + 0.5;
        double sz = p.axis == Axis.Z ? p.z + 1.0 : p.z + 0.5;
        return new Location(w, sx, p.y, sz);
    }

    private Portal build(World w, int x, int y, int z, Axis axis, UUID owner) {
        if (y - 1 < w.getMinHeight() || y + 3 >= w.getMaxHeight()) return null;
        Portal p = new Portal(UUID.randomUUID(), w.getUID(), x, y, z, axis, owner);

        Orientable portalData = (Orientable) Material.NETHER_PORTAL.createBlockData();
        portalData.setAxis(axis);
        BlockData obsidian = Material.OBSIDIAN.createBlockData();

        for (int[] c : cells(p)) {
            Block b = w.getBlockAt(c[0], c[1], c[2]); // loads the chunk if needed
            p.saved.add(c[0] + "," + c[1] + "," + c[2] + "|" + b.getBlockData().getAsString());
            b.setBlockData(c[3] == 1 ? portalData : obsidian, false);
        }
        register(p);
        return p;
    }

    private void register(Portal p) {
        portals.put(p.id, p);
        for (int[] c : cells(p)) blockIndex.put(key(p.world, c[0], c[1], c[2]), p);
    }

    /** Builds a portal 3 blocks in front of the player, facing them. */
    private Portal buildInFront(Player pl, UUID owner) {
        BlockFace f = pl.getFacing();
        Axis axis = (f == BlockFace.NORTH || f == BlockFace.SOUTH) ? Axis.X : Axis.Z;
        Location l = pl.getLocation();
        int fx = l.getBlockX() + f.getModX() * 3;
        int fz = l.getBlockZ() + f.getModZ() * 3;
        int x = axis == Axis.X ? (int) Math.round(l.getX()) - 1 : fx;
        int z = axis == Axis.X ? fz : (int) Math.round(l.getZ()) - 1;
        return build(pl.getWorld(), x, l.getBlockY(), z, axis, owner);
    }

    private void removePair(Portal p) {
        Portal other = p.pair == null ? null : portals.get(p.pair);
        remove(p);
        if (other != null) remove(other);
        save();
    }

    private void remove(Portal p) {
        World w = Bukkit.getWorld(p.world);
        if (w != null) {
            for (int i = p.saved.size() - 1; i >= 0; i--) {
                String[] s = p.saved.get(i).split("\\|", 2);
                String[] c = s[0].split(",");
                w.getBlockAt(Integer.parseInt(c[0]), Integer.parseInt(c[1]), Integer.parseInt(c[2]))
                        .setBlockData(Bukkit.createBlockData(s[1]), false);
            }
        }
        for (int[] c : cells(p)) blockIndex.remove(key(p.world, c[0], c[1], c[2]));
        portals.remove(p.id);
    }

    // ------------------------------------------------------------------ teleporting

    /**
     * Vanilla decides WHEN a player travels (about 4 seconds in a portal in survival, instantly in creative,
     * with the purple overlay and portal sounds). When that moment comes it fires PlayerPortalEvent; for our
     * portals we cancel the trip to the Nether and send the player to the linked portal instead.
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onVanillaPortal(PlayerPortalEvent e) {
        Player p = e.getPlayer();
        Portal src = findPortal(e.getFrom().getBlock());
        if (src == null) src = findPortal(p.getLocation().getBlock());
        if (src == null && !locked.contains(p.getUniqueId())) return; // not one of our portals: vanilla behaviour

        e.setCancelled(true); // never let vanilla send the player to the Nether from our portals
        if (src == null || locked.contains(p.getUniqueId())) return;

        Portal dst = src.pair == null ? null : portals.get(src.pair);
        Location to = dst == null ? null : standSpot(dst);
        if (to == null) return;

        to.setYaw(p.getLocation().getYaw());
        to.setPitch(p.getLocation().getPitch());
        locked.add(p.getUniqueId());
        p.teleportAsync(to).thenAccept(ok -> {
            if (!ok) locked.remove(p.getUniqueId());
        });
    }

    private Portal findPortal(Block feet) {
        Block head = feet.getRelative(BlockFace.UP);
        if (isPortalBlock(feet)) return blockIndex.get(key(feet));
        if (isPortalBlock(head)) return blockIndex.get(key(head));
        return null;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        locked.remove(e.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------ protection

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (blockIndex.containsKey(key(e.getBlock()))) {
            e.setCancelled(true);
            msg(e.getPlayer(), "This portal can only be removed with /portal unlink.", NamedTextColor.RED);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(b -> blockIndex.containsKey(key(b)));
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent e) {
        for (Block b : e.getBlocks()) if (blockIndex.containsKey(key(b))) { e.setCancelled(true); return; }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent e) {
        for (Block b : e.getBlocks()) if (blockIndex.containsKey(key(b))) { e.setCancelled(true); return; }
    }

    // ------------------------------------------------------------------ commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player me)) {
            msg(sender, "Only players can use this command.", NamedTextColor.RED);
            return true;
        }
        if (args.length == 0) return usage(me);

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "open" -> {
                if (!me.hasPermission("nullportals.open")) return noPerm(me);
                if (args.length == 2) openToPlayer(me, args[1]);
                else if (args.length == 4 || args.length == 5) openToCoords(me, args);
                else return usage(me);
            }
            case "unlink" -> {
                if (!me.hasPermission("nullportals.unlink")) return noPerm(me);
                unlink(me);
            }
            default -> { return usage(me); }
        }
        return true;
    }

    private boolean usage(Player p) {
        msg(p, "/portal open <player>", NamedTextColor.YELLOW);
        msg(p, "/portal open <x> <y> <z> [overworld|nether|end|worldname]", NamedTextColor.YELLOW);
        msg(p, "/portal unlink", NamedTextColor.YELLOW);
        return true;
    }

    private boolean noPerm(Player p) {
        msg(p, "You don't have permission.", NamedTextColor.RED);
        return true;
    }

    private void openToPlayer(Player me, String name) {
        Player target = Bukkit.getPlayerExact(name);
        if (target == null) { msg(me, "Player '" + name + "' is not online.", NamedTextColor.RED); return; }
        if (target.equals(me)) { msg(me, "You can't open a portal to yourself.", NamedTextColor.RED); return; }

        Portal a = buildInFront(me, me.getUniqueId());
        Portal b = buildInFront(target, me.getUniqueId());
        if (a == null || b == null) {
            if (a != null) removePair(a);
            if (b != null) removePair(b);
            msg(me, "Not enough vertical space to build the portal here.", NamedTextColor.RED);
            return;
        }
        a.pair = b.id; b.pair = a.id;
        save();
        msg(me, "Portal opened to " + target.getName() + ".", NamedTextColor.LIGHT_PURPLE);
        msg(target, me.getName() + " opened a portal to you.", NamedTextColor.LIGHT_PURPLE);
    }

    private void openToCoords(Player me, String[] args) {
        Location l = me.getLocation();
        double x, y, z;
        try {
            x = coord(args[1], l.getX());
            y = coord(args[2], l.getY());
            z = coord(args[3], l.getZ());
        } catch (NumberFormatException ex) {
            msg(me, "Invalid coordinates.", NamedTextColor.RED);
            return;
        }
        World w = me.getWorld();
        if (args.length == 5) {
            w = findWorld(args[4]);
            if (w == null) { msg(me, "Unknown dimension/world '" + args[4] + "'.", NamedTextColor.RED); return; }
        }

        Portal a = buildInFront(me, me.getUniqueId());
        Portal b = build(w, (int) Math.round(x) - 1, (int) Math.floor(y), (int) Math.floor(z), Axis.X, me.getUniqueId());
        if (a == null || b == null) {
            if (a != null) removePair(a);
            if (b != null) removePair(b);
            msg(me, "Can't build a portal there (outside the world height).", NamedTextColor.RED);
            return;
        }
        a.pair = b.id; b.pair = a.id;
        save();
        msg(me, String.format("Portal opened to %.0f %.0f %.0f in %s.", x, y, z, w.getName()), NamedTextColor.LIGHT_PURPLE);
    }

    private void unlink(Player me) {
        // 1) the portal closest to the player (within 8 blocks) ...
        Portal nearest = null;
        double best = 64.0;
        for (Portal p : portals.values()) {
            if (!p.world.equals(me.getWorld().getUID())) continue;
            Location s = standSpot(p);
            double d = s.distanceSquared(me.getLocation());
            if (d < best) { best = d; nearest = p; }
        }
        if (nearest != null) {
            removePair(nearest);
            msg(me, "Portal pair removed.", NamedTextColor.LIGHT_PURPLE);
            return;
        }
        // 2) ... otherwise everything this player opened.
        List<Portal> mine = portals.values().stream().filter(p -> me.getUniqueId().equals(p.owner)).toList();
        if (mine.isEmpty()) { msg(me, "No portals to unlink.", NamedTextColor.RED); return; }
        int n = 0;
        for (Portal p : new ArrayList<>(mine)) {
            if (portals.containsKey(p.id)) { removePair(p); n++; }
        }
        msg(me, "Removed " + n + " portal pair(s) you opened.", NamedTextColor.LIGHT_PURPLE);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            out.addAll(List.of("open", "unlink"));
        } else if (args.length == 2 && args[0].equalsIgnoreCase("open")) {
            for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
            out.add("~");
        } else if (args.length == 3 && args[0].equalsIgnoreCase("open")) {
            out.add("~");
        } else if (args.length == 4 && args[0].equalsIgnoreCase("open")) {
            out.add("~");
        } else if (args.length == 5 && args[0].equalsIgnoreCase("open")) {
            out.addAll(List.of("overworld", "nether", "end"));
            for (World w : Bukkit.getWorlds()) out.add(w.getName());
        }
        String last = args[args.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(s -> !s.toLowerCase(Locale.ROOT).startsWith(last));
        return out;
    }

    private static double coord(String s, double base) {
        if (s.startsWith("~")) return base + (s.length() == 1 ? 0 : Double.parseDouble(s.substring(1)));
        return Double.parseDouble(s);
    }

    private World findWorld(String s) {
        World.Environment env = switch (s.toLowerCase(Locale.ROOT)) {
            case "overworld", "normal" -> World.Environment.NORMAL;
            case "nether", "the_nether" -> World.Environment.NETHER;
            case "end", "the_end" -> World.Environment.THE_END;
            default -> null;
        };
        if (env == null) return Bukkit.getWorld(s);
        for (World w : Bukkit.getWorlds()) if (w.getEnvironment() == env) return w;
        return null;
    }

    private static void msg(CommandSender to, String text, NamedTextColor color) {
        to.sendMessage(Component.text(text, color));
    }

    // ------------------------------------------------------------------ persistence

    private void save() {
        YamlConfiguration yml = new YamlConfiguration();
        for (Portal p : portals.values()) {
            String k = "portals." + p.id;
            yml.set(k + ".world", p.world.toString());
            yml.set(k + ".x", p.x);
            yml.set(k + ".y", p.y);
            yml.set(k + ".z", p.z);
            yml.set(k + ".axis", p.axis.name());
            yml.set(k + ".owner", p.owner == null ? null : p.owner.toString());
            yml.set(k + ".pair", p.pair == null ? null : p.pair.toString());
            yml.set(k + ".saved", p.saved);
        }
        try {
            getDataFolder().mkdirs();
            yml.save(dataFile);
        } catch (IOException ex) {
            getLogger().severe("Could not save portals.yml: " + ex.getMessage());
        }
    }

    private void load() {
        if (!dataFile.exists()) return;
        ConfigurationSection root = YamlConfiguration.loadConfiguration(dataFile).getConfigurationSection("portals");
        if (root == null) return;
        for (String id : root.getKeys(false)) {
            ConfigurationSection s = root.getConfigurationSection(id);
            if (s == null) continue;
            try {
                String owner = s.getString("owner");
                Portal p = new Portal(UUID.fromString(id), UUID.fromString(Objects.requireNonNull(s.getString("world"))),
                        s.getInt("x"), s.getInt("y"), s.getInt("z"),
                        Axis.valueOf(s.getString("axis", "X")), owner == null ? null : UUID.fromString(owner));
                String pair = s.getString("pair");
                p.pair = pair == null ? null : UUID.fromString(pair);
                p.saved.addAll(s.getStringList("saved"));
                register(p);
            } catch (Exception ex) {
                getLogger().warning("Skipping broken portal " + id + ": " + ex.getMessage());
            }
        }
    }
}
