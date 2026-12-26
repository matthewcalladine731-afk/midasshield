package dev.midasshield;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.Tag;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Fireball;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.SpectralArrow;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.potion.PotionType;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Midas Shield:
 *  - Every hit blocked by the shield is sent back to whoever (or whatever) hit it:
 *    same damage, plus knockback, fire and the usual on-hit effects.
 *  - Sneak + right-click with it to swap places with the entity you are looking at.
 */
public final class MidasShieldPlugin extends JavaPlugin implements Listener, CommandExecutor {

    private NamespacedKey shieldKey;
    private final Map<UUID, Long> swapCooldowns = new HashMap<>();

    /** True while we are dealing reflected damage, so reflections can't bounce forever. */
    private boolean reflecting = false;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        shieldKey = new NamespacedKey(this, "midas_shield");
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("midasshield").setExecutor(this);
    }

    // ------------------------------------------------------------------
    // The item
    // ------------------------------------------------------------------

    private ItemStack createShield() {
        ItemStack shield = new ItemStack(Material.SHIELD);
        shield.editMeta(meta -> {
            meta.displayName(Component.text("Midas Shield", NamedTextColor.GOLD, TextDecoration.BOLD)
                    .decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(
                    Component.text("Reflects every hit back at the attacker.", NamedTextColor.GRAY)
                            .decoration(TextDecoration.ITALIC, false),
                    Component.text("Sneak + right-click: swap places with what you look at.", NamedTextColor.GRAY)
                            .decoration(TextDecoration.ITALIC, false)));
            meta.setUnbreakable(true);
            meta.setEnchantmentGlintOverride(true);
            meta.getPersistentDataContainer().set(shieldKey, PersistentDataType.BYTE, (byte) 1);
        });
        return shield;
    }

    private boolean isMidasShield(ItemStack item) {
        if (item == null || item.getType() != Material.SHIELD || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(shieldKey, PersistentDataType.BYTE);
    }

    // ------------------------------------------------------------------
    // Reflecting blocked hits
    // ------------------------------------------------------------------

    @SuppressWarnings("deprecation")
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockedHit(EntityDamageByEntityEvent event) {
        if (reflecting) return;
        if (!(event.getEntity() instanceof Player defender)) return;

        // Was this hit actually blocked by a raised shield?
        if (!event.isApplicable(EntityDamageEvent.DamageModifier.BLOCKING)) return;
        if (event.getDamage(EntityDamageEvent.DamageModifier.BLOCKING) >= 0) return;
        if (!isMidasShield(defender.getActiveItem())) return;

        // Who should get it back?
        Entity raw = event.getDamager();

        // Axes beat the shield: nothing is reflected and the normal game rules apply,
        // so the hit is blocked and the shield is disabled for a few seconds.
        if (raw instanceof LivingEntity melee && melee.getEquipment() != null
                && Tag.ITEMS_AXES.isTagged(melee.getEquipment().getItemInMainHand().getType())) {
            return;
        }

        LivingEntity attacker = null;
        if (raw instanceof Projectile projectile && projectile.getShooter() instanceof LivingEntity shooter) {
            attacker = shooter;
        } else if (raw instanceof TNTPrimed tnt && tnt.getSource() instanceof LivingEntity source) {
            attacker = source;
        } else if (raw instanceof LivingEntity living) {
            attacker = living;
        }
        if (attacker == null || attacker.equals(defender)) return; // nothing to reflect to; normal block

        double amount = event.getDamage(EntityDamageEvent.DamageModifier.BASE)
                * getConfig().getDouble("reflect-multiplier", 1.0);

        event.setCancelled(true); // the shield owner takes nothing

        reflecting = true;
        try {
            attacker.damage(amount, defender);
            applyReflectedEffects(raw, attacker, defender);
        } finally {
            reflecting = false;
        }

        Location at = defender.getLocation().add(0, 1.2, 0);
        defender.getWorld().playSound(at, Sound.ITEM_SHIELD_BLOCK, 1.0f, 1.0f);
        defender.getWorld().spawnParticle(Particle.CRIT, at, 12, 0.3, 0.3, 0.3, 0.2);
    }

    private void applyReflectedEffects(Entity raw, LivingEntity attacker, Player defender) {
        double knockback = 0.4;
        double lift = 0.35;

        if (raw instanceof WindCharge) {
            knockback = 1.2;
            lift = 0.7;
        }

        // Fire (flaming arrows, fireballs)
        if (raw.getFireTicks() > 0 || raw instanceof Fireball) {
            attacker.setFireTicks(Math.max(attacker.getFireTicks(), 100));
        }

        // Arrow potion effects (tipped and spectral arrows)
        if (raw instanceof Arrow arrow) {
            PotionType base = arrow.getBasePotionType();
            if (base != null) {
                for (PotionEffect effect : base.getPotionEffects()) {
                    attacker.addPotionEffect(new PotionEffect(effect.getType(),
                            Math.max(1, effect.getDuration() / 8), effect.getAmplifier()));
                }
            }
            for (PotionEffect effect : arrow.getCustomEffects()) {
                attacker.addPotionEffect(new PotionEffect(effect.getType(),
                        Math.max(1, effect.getDuration() / 8), effect.getAmplifier()));
            }
        }
        if (raw instanceof SpectralArrow) {
            attacker.addPotionEffect(new PotionEffect(PotionEffectType.GLOWING, 200, 0));
        }

        // Melee attackers: weapon enchantments and mob on-hit effects
        if (raw instanceof LivingEntity melee) {
            EntityEquipment equipment = melee.getEquipment();
            if (equipment != null) {
                ItemStack weapon = equipment.getItemInMainHand();
                knockback += 0.5 * weapon.getEnchantmentLevel(Enchantment.KNOCKBACK);
                int fireAspect = weapon.getEnchantmentLevel(Enchantment.FIRE_ASPECT);
                if (fireAspect > 0) {
                    attacker.setFireTicks(Math.max(attacker.getFireTicks(), fireAspect * 80));
                }
            }

            Difficulty difficulty = melee.getWorld().getDifficulty();
            switch (melee.getType()) {
                case CAVE_SPIDER -> {
                    int seconds = switch (difficulty) {
                        case NORMAL -> 7;
                        case HARD -> 15;
                        default -> 0;
                    };
                    if (seconds > 0) {
                        attacker.addPotionEffect(new PotionEffect(PotionEffectType.POISON, seconds * 20, 0));
                    }
                }
                case WITHER_SKELETON ->
                        attacker.addPotionEffect(new PotionEffect(PotionEffectType.WITHER, 200, 0));
                case HUSK ->
                        attacker.addPotionEffect(new PotionEffect(PotionEffectType.HUNGER, 140, 0));
                default -> { }
            }
        }

        // Knockback away from the shield
        Vector push = attacker.getLocation().toVector().subtract(defender.getLocation().toVector()).setY(0);
        if (push.lengthSquared() > 0.0001) {
            push.normalize().multiply(knockback);
        }
        push.setY(lift);
        attacker.setVelocity(attacker.getVelocity().add(push));
    }

    // ------------------------------------------------------------------
    // Sneak + right-click: swap places
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.NORMAL)
    public void onSwap(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (event.useItemInHand() == Event.Result.DENY) return;
        if (!isMidasShield(event.getItem())) return;

        Player player = event.getPlayer();
        if (!player.isSneaking()) return;

        event.setCancelled(true); // don't raise the shield for the swap

        long now = System.currentTimeMillis();
        long cooldownMs = (long) (getConfig().getDouble("swap-cooldown-seconds", 2.0) * 1000L);
        Long last = swapCooldowns.get(player.getUniqueId());
        if (last != null && now - last < cooldownMs) {
            return;
        }

        double range = getConfig().getDouble("swap-range", 30.0);
        Location eye = player.getEyeLocation();
        Vector direction = eye.getDirection();
        World world = player.getWorld();

        RayTraceResult entityHit = world.rayTraceEntities(eye, direction, range, 0.5,
                e -> !e.equals(player) && e.isValid()
                        && !(e instanceof Player p && p.getGameMode() == GameMode.SPECTATOR));
        if (entityHit == null || entityHit.getHitEntity() == null) {
            player.sendActionBar(Component.text("Nothing to swap with", NamedTextColor.GRAY));
            return;
        }

        // Walls block the swap
        RayTraceResult blockHit = world.rayTraceBlocks(eye, direction, range, FluidCollisionMode.NEVER, true);
        if (blockHit != null && blockHit.getHitPosition().distanceSquared(eye.toVector())
                < entityHit.getHitPosition().distanceSquared(eye.toVector())) {
            player.sendActionBar(Component.text("Something is in the way", NamedTextColor.GRAY));
            return;
        }

        swapWith(player, entityHit.getHitEntity());
        swapCooldowns.put(player.getUniqueId(), now);
    }

    private void swapWith(Player player, Entity target) {
        // Each keeps their own facing; only the positions trade places
        Location playerSpot = player.getLocation();
        Location targetSpot = target.getLocation();

        Location toTarget = playerSpot.clone();
        toTarget.setYaw(targetSpot.getYaw());
        toTarget.setPitch(targetSpot.getPitch());

        Location toPlayer = targetSpot.clone();
        toPlayer.setYaw(playerSpot.getYaw());
        toPlayer.setPitch(playerSpot.getPitch());

        if (target.isInsideVehicle()) target.leaveVehicle();
        if (player.isInsideVehicle()) player.leaveVehicle();

        if (!target.teleport(toTarget, PlayerTeleportEvent.TeleportCause.PLUGIN)) {
            player.sendActionBar(Component.text("Can't swap with that", NamedTextColor.RED));
            return;
        }
        player.teleport(toPlayer, PlayerTeleportEvent.TeleportCause.PLUGIN);

        World world = player.getWorld();
        world.playSound(playerSpot, Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 1.2f);
        world.playSound(targetSpot, Sound.ENTITY_ENDERMAN_TELEPORT, 1.0f, 1.2f);
        world.spawnParticle(Particle.PORTAL, playerSpot.clone().add(0, 1, 0), 30, 0.3, 0.6, 0.3, 0.5);
        world.spawnParticle(Particle.PORTAL, targetSpot.clone().add(0, 0.5, 0), 30, 0.3, 0.4, 0.3, 0.5);
    }

    // ------------------------------------------------------------------
    // Commands: /midasshield <give|reload> [player]
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) return false;

        switch (args[0].toLowerCase()) {
            case "reload" -> {
                reloadConfig();
                sender.sendMessage(Component.text("MidasShield config reloaded.", NamedTextColor.GREEN));
                return true;
            }
            case "give" -> {
                Player target;
                if (args.length >= 2) {
                    target = Bukkit.getPlayer(args[1]);
                    if (target == null) {
                        sender.sendMessage(Component.text("Player not found.", NamedTextColor.RED));
                        return true;
                    }
                } else if (sender instanceof Player self) {
                    target = self;
                } else {
                    sender.sendMessage(Component.text("Console must specify a player.", NamedTextColor.RED));
                    return true;
                }
                for (ItemStack left : target.getInventory().addItem(createShield()).values()) {
                    target.getWorld().dropItem(target.getLocation(), left);
                }
                sender.sendMessage(Component.text("Gave the Midas Shield to " + target.getName() + ".",
                        NamedTextColor.GREEN));
                return true;
            }
            default -> {
                return false;
            }
        }
    }
}
