package com.modforge.commandrules;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;

import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.TypedActionResult;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static net.minecraft.server.command.CommandManager.literal;

public class CommandRulesMod implements ModInitializer {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("command-rules-mogef6ab");

    private static final int MIN_MULTI = 1;
    private static final int MAX_MULTI = 1000;

    private static final class MultiState {
        private volatile boolean enabled;
        private volatile int value;

        private MultiState() {
            this.enabled = false;
            this.value = 1;
        }
    }

    // Kept per-player to avoid any uncertainty about cross-world storage APIs.
    private static final ConcurrentHashMap<UUID, MultiState> BLOCK_MULTI = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<UUID, MultiState> MOB_MULTI = new ConcurrentHashMap<>();

    private static MultiState stateFor(ConcurrentHashMap<UUID, MultiState> map, ServerPlayerEntity player) {
        return map.computeIfAbsent(player.getUuid(), k -> new MultiState());
    }

    @Override
    public void onInitialize() {
        try {
            registerCommands();
        } catch (Throwable t) {
            LOGGER.error("Failed to register commands", t);
        }

        // Keep maps from growing forever if players leave.
        try {
            ServerTickEvents.END_SERVER_TICK.register(server -> {
                try {
                    for (UUID id : BLOCK_MULTI.keySet()) {
                        if (server.getPlayerManager().getPlayer(id) == null) {
                            BLOCK_MULTI.remove(id);
                        }
                    }
                    for (UUID id : MOB_MULTI.keySet()) {
                        if (server.getPlayerManager().getPlayer(id) == null) {
                            MOB_MULTI.remove(id);
                        }
                    }
                } catch (Throwable t) {
                    LOGGER.error("Error while pruning multiplier state", t);
                }
            });
        } catch (Throwable t) {
            LOGGER.error("Failed to register server tick event", t);
        }

        // Minimal, safe demonstration hook: using a bone will report current multipliers and show particles.
        // Avoids unstable spawn/loot APIs without mixins.
        try {
            UseItemCallback.EVENT.register((player, world, hand) -> {
                try {
                    ItemStack stack = player.getStackInHand(hand);
                    if (!world.isClient && stack.isOf(Items.BONE) && player instanceof ServerPlayerEntity serverPlayer) {
                        MultiState bs = stateFor(BLOCK_MULTI, serverPlayer);
                        MultiState ms = stateFor(MOB_MULTI, serverPlayer);

                        String msg = "BlockMulti=" + (bs.enabled ? ("on x" + bs.value) : "off") + ", MobMulti=" + (ms.enabled ? ("on x" + ms.value) : "off");
                        serverPlayer.sendMessage(Text.literal(msg));

                        double px = serverPlayer.getX();
                        double py = serverPlayer.getY();
                        double pz = serverPlayer.getZ();
                        serverPlayer.getEntityWorld().spawnParticles(ParticleTypes.HEART, px, py + 1.0, pz, 5, 0.5, 0.5, 0.5, 0.0);

                        return TypedActionResult.success(stack);
                    }
                } catch (Throwable t) {
                    LOGGER.error("UseItemCallback error", t);
                }
                return TypedActionResult.pass(player.getStackInHand(hand));
            });
        } catch (Throwable t) {
            LOGGER.error("Failed to register UseItemCallback", t);
        }
    }

    private static void registerCommands() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, env) -> {
            try {
                registerMultiplierCommand(dispatcher);
            } catch (Throwable t) {
                LOGGER.error("Error registering /multiplier", t);
            }

            try {
                registerMobMultiCommand(dispatcher);
            } catch (Throwable t) {
                LOGGER.error("Error registering /mobmulti", t);
            }
        });
    }

    private static void registerMultiplierCommand(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(
            literal("multiplier")
                .then(literal("on").executes(ctx -> setToggle(ctx, BLOCK_MULTI, true, null)))
                .then(literal("off").executes(ctx -> setToggle(ctx, BLOCK_MULTI, false, null)))
                .then(net.minecraft.server.command.CommandManager.argument("number", IntegerArgumentType.integer(MIN_MULTI, MAX_MULTI))
                    .executes(ctx -> {
                        int value = IntegerArgumentType.getInteger(ctx, "number");
                        return setToggle(ctx, BLOCK_MULTI, true, value);
                    })
                )
        );
    }

    private static void registerMobMultiCommand(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(
            literal("mobmulti")
                .then(literal("on").executes(ctx -> setToggle(ctx, MOB_MULTI, true, null)))
                .then(literal("off").executes(ctx -> setToggle(ctx, MOB_MULTI, false, null)))
                .then(net.minecraft.server.command.CommandManager.argument("number", IntegerArgumentType.integer(MIN_MULTI, MAX_MULTI))
                    .executes(ctx -> {
                        int value = IntegerArgumentType.getInteger(ctx, "number");
                        return setToggle(ctx, MOB_MULTI, true, value);
                    })
                )
        );
    }

    private static int setToggle(CommandContext<ServerCommandSource> ctx, ConcurrentHashMap<UUID, MultiState> map, boolean enabled, Integer newValue) {
        try {
            ServerPlayerEntity player;
            try {
                player = ctx.getSource().getPlayer();
            } catch (CommandSyntaxException e) {
                ctx.getSource().sendFeedback(() -> Text.literal("This command must be used by a player."), false);
                return 0;
            }

            MultiState st = stateFor(map, player);
            st.enabled = enabled;
            if (newValue != null) {
                int clamped = clamp(newValue, MIN_MULTI, MAX_MULTI);
                st.value = clamped;
            } else {
                if (st.value < MIN_MULTI) {
                    st.value = MIN_MULTI;
                }
            }

            final String name = (map == MOB_MULTI) ? "mobmulti" : "multiplier";
            final String status;
            if (!st.enabled) {
                status = name + " set to off";
            } else {
                status = name + " set to on (x" + st.value + ")";
            }
            ctx.getSource().sendFeedback(() -> Text.literal(status), false);
            return 1;
        } catch (Throwable t) {
            LOGGER.error("Command execution error", t);
            try {
                ctx.getSource().sendFeedback(() -> Text.literal("An error occurred while executing the command."), false);
            } catch (Throwable t2) {
                LOGGER.error("Failed to send error feedback", t2);
            }
            return 0;
        }
    }

    private static int clamp(int v, int min, int max) {
        if (v < min) return min;
        if (v > max) return max;
        return v;
    }

    // Accessors for other classes (if later expanded without mixins) - kept here for completeness.
    public static int getBlockMultiplier(ServerPlayerEntity player) {
        try {
            MultiState st = BLOCK_MULTI.get(player.getUuid());
            if (st == null || !st.enabled) return 1;
            return clamp(st.value, MIN_MULTI, MAX_MULTI);
        } catch (Throwable t) {
            LOGGER.error("Failed to get block multiplier", t);
            return 1;
        }
    }

    public static int getMobMultiplier(ServerPlayerEntity player) {
        try {
            MultiState st = MOB_MULTI.get(player.getUuid());
            if (st == null || !st.enabled) return 1;
            return clamp(st.value, MIN_MULTI, MAX_MULTI);
        } catch (Throwable t) {
            LOGGER.error("Failed to get mob multiplier", t);
            return 1;
        }
    }
}
