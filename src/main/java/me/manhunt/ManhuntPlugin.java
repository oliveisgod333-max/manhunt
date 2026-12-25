package me.manhunt;

import io.papermc.paper.scoreboard.numbers.NumberFormat;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.*;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scoreboard.Criteria;
import org.bukkit.scoreboard.DisplaySlot;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Score;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public final class ManhuntPlugin extends JavaPlugin implements Listener {

    private enum Role { RUNNER, HUNTER }

    private final Map<UUID, Role> roles = new HashMap<>();
    private final Set<UUID> deadRunners = new HashSet<>();
    private final Map<UUID, Integer> reviveAt = new HashMap<>(); // 헌터 부활 시각(게임 초)
    private final Set<UUID> justDied = new HashSet<>();
    private final Map<UUID, Long> cooldowns = new HashMap<>();

    private boolean running;
    private String gameId;
    private int seconds;
    private BukkitTask ticker;
    private Scoreboard board;
    private Objective objective;

    private NamespacedKey compassKey;
    private NamespacedKey gameKey;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        compassKey = new NamespacedKey(this, "tracker");
        gameKey = new NamespacedKey(this, "game");
        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override
    public void onDisable() {
        if (running) stopGame();
    }

    // ───────────── 명령어 ─────────────

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length != 1) return false;
        switch (args[0]) {
            case "시작" -> startGame(sender);
            case "중단" -> {
                if (!running) {
                    sender.sendMessage(Component.text("진행 중인 게임이 없습니다.", NamedTextColor.RED));
                } else {
                    stopGame();
                    Bukkit.broadcast(Component.text("[맨헌트] 게임이 중단되었습니다.", NamedTextColor.YELLOW));
                }
            }
            case "러너구역" -> setZone(sender, "runner", "러너");
            case "헌터구역" -> setZone(sender, "hunter", "헌터");
            default -> { return false; }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1) return List.of();
        return List.of("시작", "중단", "러너구역", "헌터구역").stream()
                .filter(s -> s.startsWith(args[0])).toList();
    }

    private void setZone(CommandSender sender, String key, String name) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("게임 안에서 사용해주세요.");
            return;
        }
        getConfig().set("zones." + key, player.getLocation());
        saveConfig();
        player.sendMessage(Component.text(name + "구역을 현재 위치 기준 반경 "
                + getConfig().getInt("zone-radius") + "칸으로 설정했습니다.", NamedTextColor.GREEN));
    }

    // ───────────── 게임 시작 / 종료 ─────────────

    private void startGame(CommandSender sender) {
        String error = null;
        if (running) error = "이미 게임이 진행 중입니다.";
        else if (getConfig().getLocation("zones.runner") == null) error = "/맨헌트 러너구역 을 먼저 설정해주세요.";
        else if (getConfig().getLocation("zones.hunter") == null) error = "/맨헌트 헌터구역 을 먼저 설정해주세요.";
        else if (Bukkit.getOnlinePlayers().size() < 2) error = "최소 2명이 필요합니다.";
        if (error != null) {
            sender.sendMessage(Component.text(error, NamedTextColor.RED));
            return;
        }

        resetData();
        running = true;
        gameId = UUID.randomUUID().toString();

        board = Bukkit.getScoreboardManager().getNewScoreboard();
        objective = board.registerNewObjective("manhunt", Criteria.DUMMY,
                Component.text("맨헌트", NamedTextColor.GOLD));
        objective.setDisplaySlot(DisplaySlot.SIDEBAR);
        objective.numberFormat(NumberFormat.blank());

        List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        Collections.shuffle(players);
        int runnerCount = (int) Math.round(players.size() / (getConfig().getDouble("hunters-per-runner") + 1));
        runnerCount = Math.max(1, Math.min(runnerCount, players.size() - 1));

        for (int i = 0; i < players.size(); i++) {
            join(players.get(i), i < runnerCount ? Role.RUNNER : Role.HUNTER);
        }

        ticker = Bukkit.getScheduler().runTaskTimer(this, this::tick, 20L, 20L);
        updateBoard();
        Bukkit.broadcast(Component.text("[맨헌트] 시작! 러너 " + runnerCount + "명 / 헌터 "
                + (players.size() - runnerCount) + "명", NamedTextColor.GOLD));
    }

    private void join(Player player, Role role) {
        roles.put(player.getUniqueId(), role);
        player.getPersistentDataContainer().set(gameKey, PersistentDataType.STRING, gameId);

        if (player.isDead()) player.spigot().respawn();
        player.closeInventory();
        player.leaveVehicle();
        if (getConfig().getBoolean("clear-inventory")) player.getInventory().clear();
        player.clearActivePotionEffects();
        player.setGameMode(GameMode.SURVIVAL);
        player.setHealth(20);
        player.setFoodLevel(20);
        player.setSaturation(5);
        player.setFireTicks(0);
        player.setFallDistance(0);
        player.teleport(randomSpot(role == Role.RUNNER ? "runner" : "hunter"));

        player.getInventory().addItem(new ItemStack(Material.IRON_PICKAXE), new ItemStack(Material.COOKED_BEEF, 16));
        if (role == Role.HUNTER) giveCompass(player);
        player.setScoreboard(board);

        boolean runner = role == Role.RUNNER;
        player.showTitle(Title.title(
                Component.text(runner ? "당신은 러너!" : "당신은 헌터!", runner ? NamedTextColor.GREEN : NamedTextColor.RED),
                Component.text(runner ? "잡히기 전에 엔더드래곤을 처치하세요" : "러너를 모두 잡으세요")));
        if (isFrozen(player)) blind(player);
    }

    private void stopGame() {
        running = false;
        if (ticker != null) ticker.cancel();
        for (Player player : Bukkit.getOnlinePlayers()) cleanup(player);
        resetData();
    }

    private void cleanup(Player player) {
        if (!player.getPersistentDataContainer().has(gameKey)) return;
        player.getPersistentDataContainer().remove(gameKey);
        if (player.isDead()) player.spigot().respawn();
        player.setGameMode(GameMode.SURVIVAL);
        player.removePotionEffect(PotionEffectType.BLINDNESS);
        for (ItemStack item : player.getInventory().getContents()) {
            if (isCompass(item)) player.getInventory().remove(item);
        }
        if (isCompass(player.getInventory().getItemInOffHand())) player.getInventory().setItemInOffHand(null);
        player.setCooldown(Material.COMPASS, 0);
        player.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
    }

    private void resetData() {
        roles.clear();
        deadRunners.clear();
        reviveAt.clear();
        justDied.clear();
        cooldowns.clear();
        seconds = 0;
    }

    private void win(Role winner) {
        stopGame();
        Component title = winner == Role.RUNNER
                ? Component.text("러너 승리!", NamedTextColor.GREEN)
                : Component.text("헌터 승리!", NamedTextColor.RED);
        for (Player p : Bukkit.getOnlinePlayers()) p.showTitle(Title.title(title, Component.empty()));
        Bukkit.broadcast(Component.text("[맨헌트] ").append(title));
    }

    // ───────────── 매초 처리 ─────────────

    private void tick() {
        seconds++;
        int wait = getConfig().getInt("hunter-wait-seconds");
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (roles.get(player.getUniqueId()) != Role.HUNTER) continue;
            UUID id = player.getUniqueId();
            if (reviveAt.containsKey(id)) {
                int left = reviveAt.get(id) - seconds;
                if (left > 0) player.sendActionBar(Component.text("부활까지 " + left + "초", NamedTextColor.YELLOW));
                else if (!player.isDead()) revive(player);
            } else if (seconds < wait) {
                blind(player);
                player.sendActionBar(Component.text("출발까지 " + (wait - seconds) + "초", NamedTextColor.RED));
            } else if (seconds == wait) {
                player.removePotionEffect(PotionEffectType.BLINDNESS);
                player.showTitle(Title.title(Component.text("추격 시작!", NamedTextColor.RED), Component.empty()));
            }
        }
        if (seconds == wait) Bukkit.broadcast(Component.text("[맨헌트] 헌터가 출발했습니다!", NamedTextColor.RED));
        updateBoard();
    }

    private void updateBoard() {
        long runners = roles.entrySet().stream()
                .filter(e -> e.getValue() == Role.RUNNER && !deadRunners.contains(e.getKey())).count();
        long hunters = roles.entrySet().stream()
                .filter(e -> e.getValue() == Role.HUNTER && Bukkit.getPlayer(e.getKey()) != null).count();
        line("runner", 3, Component.text("남은 러너: " + runners + "명", NamedTextColor.GREEN));
        line("hunter", 2, Component.text("헌터: " + hunters + "명", NamedTextColor.RED));
        line("time", 1, Component.text(String.format("진행 시간: %02d:%02d:%02d",
                seconds / 3600, seconds / 60 % 60, seconds % 60), NamedTextColor.WHITE));
    }

    private void line(String entry, int order, Component text) {
        Score score = objective.getScore(entry);
        score.setScore(order);
        score.customName(text);
    }

    // ───────────── 도우미 ─────────────

    private Location randomSpot(String key) {
        Location center = Objects.requireNonNull(getConfig().getLocation("zones." + key));
        int radius = getConfig().getInt("zone-radius");
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < 40; i++) {
            int dx = random.nextInt(-radius, radius + 1);
            int dz = random.nextInt(-radius, radius + 1);
            if (dx * dx + dz * dz > radius * radius) continue;
            for (int dy = 3; dy >= -4; dy--) {
                Block feet = center.clone().add(dx, dy, dz).getBlock();
                Block floor = feet.getRelative(0, -1, 0);
                if (floor.getType().isSolid() && feet.isPassable() && !feet.isLiquid()
                        && feet.getRelative(0, 1, 0).isPassable() && !feet.getRelative(0, 1, 0).isLiquid()) {
                    Location spot = feet.getLocation().add(0.5, 0, 0.5);
                    spot.setYaw(center.getYaw());
                    return spot;
                }
            }
        }
        return center.clone();
    }

    private boolean isFrozen(Player player) {
        return running && roles.get(player.getUniqueId()) == Role.HUNTER
                && seconds < getConfig().getInt("hunter-wait-seconds");
    }

    private void blind(Player player) {
        player.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, 60, 0, false, false));
    }

    private void giveCompass(Player player) {
        if (Arrays.stream(player.getInventory().getContents()).anyMatch(this::isCompass)) return;
        ItemStack item = new ItemStack(Material.COMPASS);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("추격 나침반", NamedTextColor.RED));
        meta.getPersistentDataContainer().set(compassKey, PersistentDataType.BOOLEAN, true);
        item.setItemMeta(meta);
        player.getInventory().addItem(item);
    }

    private boolean isCompass(ItemStack item) {
        return item != null && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(compassKey);
    }

    private void revive(Player player) {
        reviveAt.remove(player.getUniqueId());
        player.setSpectatorTarget(null);
        player.teleport(randomSpot("hunter"));
        player.setGameMode(GameMode.SURVIVAL);
        player.setHealth(20);
        player.setFoodLevel(20);
        player.setFireTicks(0);
        player.setFallDistance(0);
        giveCompass(player);
        player.sendMessage(Component.text("부활했습니다!", NamedTextColor.GREEN));
    }

    private void track(Player hunter) {
        long now = System.currentTimeMillis();
        long until = cooldowns.getOrDefault(hunter.getUniqueId(), 0L);
        if (now < until) {
            hunter.sendActionBar(Component.text("쿨타임 " + ((until - now + 999) / 1000) + "초", NamedTextColor.GRAY));
            return;
        }
        Player nearest = null;
        double best = Double.MAX_VALUE;
        for (Player p : hunter.getWorld().getPlayers()) {
            if (roles.get(p.getUniqueId()) != Role.RUNNER || deadRunners.contains(p.getUniqueId())) continue;
            double d = p.getLocation().distanceSquared(hunter.getLocation());
            if (d < best) {
                best = d;
                nearest = p;
            }
        }
        if (nearest == null) {
            hunter.sendActionBar(Component.text("같은 차원에 러너가 없습니다!", NamedTextColor.GRAY));
            return;
        }
        int cooldown = getConfig().getInt("compass-cooldown-seconds");
        cooldowns.put(hunter.getUniqueId(), now + cooldown * 1000L);
        hunter.setCooldown(Material.COMPASS, cooldown * 20);

        Location l = nearest.getLocation();
        Component message = Component.text(nearest.getName() + "님의 위치는 X: " + l.getBlockX()
                + ", Y: " + l.getBlockY() + ", Z: " + l.getBlockZ() + " 입니다!", NamedTextColor.YELLOW);
        String game = gameId;
        // 액션바는 금방 사라지므로 몇 번 다시 보냄
        for (int i = 0; i < 3; i++) {
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (running && game.equals(gameId) && hunter.isOnline()) hunter.sendActionBar(message);
            }, i * 40L);
        }
    }

    // ───────────── 접속 / 사망 / 승리 ─────────────

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        // 접속 처리가 끝난 다음 틱에 적용
        Bukkit.getScheduler().runTask(this, () -> {
            if (!player.isOnline()) return;
            String tag = player.getPersistentDataContainer().get(gameKey, PersistentDataType.STRING);
            if (!running) {
                if (tag != null) cleanup(player); // 지난 게임의 상태 정리
                return;
            }
            UUID id = player.getUniqueId();
            if (!roles.containsKey(id)) {
                join(player, Role.HUNTER); // 중간 참가자는 무조건 헌터
                return;
            }
            player.setScoreboard(board);
            if (player.isDead()) player.spigot().respawn();
            if (deadRunners.contains(id) || reviveAt.containsKey(id)) player.setGameMode(GameMode.SPECTATOR);
        });
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        Role role = roles.get(player.getUniqueId());
        if (!running || role == null) return;
        event.getDrops().removeIf(this::isCompass);
        justDied.add(player.getUniqueId());

        if (role == Role.RUNNER) {
            deadRunners.add(player.getUniqueId());
            Bukkit.broadcast(Component.text("[맨헌트] 러너 " + player.getName() + " 탈락!", NamedTextColor.RED));
        } else {
            reviveAt.put(player.getUniqueId(), seconds + getConfig().getInt("hunter-respawn-seconds"));
        }

        String game = gameId;
        Bukkit.getScheduler().runTask(this, () -> {
            if (!running || !game.equals(gameId)) return;
            if (player.isOnline() && player.isDead()) player.spigot().respawn();
            boolean anyRunner = roles.entrySet().stream()
                    .anyMatch(e -> e.getValue() == Role.RUNNER && !deadRunners.contains(e.getKey()));
            if (!anyRunner) win(Role.HUNTER);
            else updateBoard();
        });
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        if (!running || !justDied.remove(player.getUniqueId())) return;
        event.setRespawnLocation(player.getLocation());
        Bukkit.getScheduler().runTask(this, () -> {
            UUID id = player.getUniqueId();
            if (running && (deadRunners.contains(id) || reviveAt.containsKey(id))) {
                player.setGameMode(GameMode.SPECTATOR);
            }
        });
    }

    @EventHandler
    public void onDragonDeath(EntityDeathEvent event) {
        if (running && event.getEntity() instanceof EnderDragon) win(Role.RUNNER);
    }

    // ───────────── 공격 제한 ─────────────

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!running) return;
        Entity victim = event.getEntity();
        Entity source = event.getDamageSource().getCausingEntity();
        if (source instanceof Tameable pet && pet.getOwnerUniqueId() != null) {
            source = Bukkit.getPlayer(pet.getOwnerUniqueId());
        }
        Player attacker = source instanceof Player p ? p : null;

        if (victim instanceof Player target && isFrozen(target)) {
            event.setCancelled(true);
            return;
        }
        if (attacker == null) return;
        if (isFrozen(attacker)) {
            event.setCancelled(true);
            return;
        }
        Role role = roles.get(attacker.getUniqueId());
        boolean dragon = victim instanceof EnderDragon
                || (victim instanceof ComplexEntityPart part && part.getParent() instanceof EnderDragon);
        if (dragon && role == Role.HUNTER) {
            event.setCancelled(true);
        } else if (victim instanceof Player target && !target.equals(attacker)
                && role != null && role == roles.get(target.getUniqueId())) {
            event.setCancelled(true); // 같은 팀 공격 금지
        }
    }

    // ───────────── 헌터 대기 / 나침반 ─────────────

    @EventHandler(ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (!isFrozen(event.getPlayer()) || !event.hasChangedPosition()) return;
        Location stay = event.getFrom().clone();
        stay.setYaw(event.getTo().getYaw());
        stay.setPitch(event.getTo().getPitch());
        event.setTo(stay);
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!running) return;
        if (isFrozen(player)) {
            event.setCancelled(true);
            return;
        }
        if (roles.get(player.getUniqueId()) != Role.HUNTER) return;

        // 엔드에서 침대·정박기 폭발로 드래곤을 공격하는 것 방지
        Block block = event.getClickedBlock();
        if (event.getAction() == Action.RIGHT_CLICK_BLOCK && block != null
                && block.getWorld().getEnvironment() == World.Environment.THE_END
                && (Tag.BEDS.isTagged(block.getType()) || block.getType() == Material.RESPAWN_ANCHOR)) {
            event.setCancelled(true);
            return;
        }
        if (!event.getAction().isRightClick() || !isCompass(event.getItem())) return;
        if (event.getHand() == EquipmentSlot.OFF_HAND && isCompass(player.getInventory().getItemInMainHand())) return;
        event.setCancelled(true);
        track(player);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (isFrozen(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (isFrozen(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && isFrozen(player)) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        if (isCompass(event.getItemDrop().getItemStack())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityClick(PlayerInteractEntityEvent event) {
        ItemStack item = event.getPlayer().getInventory().getItem(event.getHand());
        if (isFrozen(event.getPlayer()) || isCompass(item)) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        // 상자 등 다른 보관함에 나침반을 넣지 못하게 함
        if (event.getView().getTopInventory().getType() == InventoryType.CRAFTING) return;
        ItemStack hotbar = event.getHotbarButton() >= 0
                ? event.getWhoClicked().getInventory().getItem(event.getHotbarButton()) : null;
        boolean offhand = event.getClick() == org.bukkit.event.inventory.ClickType.SWAP_OFFHAND
                && isCompass(event.getWhoClicked().getInventory().getItemInOffHand());
        if (isCompass(event.getCurrentItem()) || isCompass(event.getCursor()) || isCompass(hotbar) || offhand) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getType() != InventoryType.CRAFTING
                && isCompass(event.getOldCursor())) event.setCancelled(true);
    }
}
