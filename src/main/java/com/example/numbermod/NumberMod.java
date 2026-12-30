package com.example.numbermod;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.blocks.BlockStateArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.awt.Font;
import java.awt.Shape;
import java.awt.font.FontRenderContext;
import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.util.*;

public class NumberMod implements ModInitializer {
    private static final int BLOCKS_PER_TICK = 4000;
    private static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

    private record Change(ServerLevel level, BlockPos pos, BlockState state) {}

    private final ArrayDeque<Change> queue = new ArrayDeque<>();
    private final Map<UUID, List<Change>> undo = new HashMap<>();

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) -> dispatcher.register(
            Commands.literal("number")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("undo").executes(this::undo))
                .then(Commands.argument("text", StringArgumentType.word())
                    .executes(c -> build(c, 20, Blocks.OBSIDIAN.defaultBlockState(), null, 40))
                    .then(Commands.argument("depth", IntegerArgumentType.integer(1, 128))
                        .executes(c -> build(c, depth(c), Blocks.OBSIDIAN.defaultBlockState(), null, 40))
                        .then(Commands.argument("block", BlockStateArgument.block(access))
                            .executes(c -> build(c, depth(c), block(c, "block"), null, 40))
                            .then(Commands.argument("top", BlockStateArgument.block(access))
                                .executes(c -> build(c, depth(c), block(c, "block"), block(c, "top"), 40))
                                .then(Commands.argument("size", IntegerArgumentType.integer(9, 128))
                                    .executes(c -> build(c, depth(c), block(c, "block"), block(c, "top"),
                                        IntegerArgumentType.getInteger(c, "size")))))))) ));

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            for (int i = 0; i < BLOCKS_PER_TICK && !queue.isEmpty(); i++) {
                Change ch = queue.poll();
                ch.level().setBlock(ch.pos(), ch.state(), FLAGS);
            }
        });

        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            queue.clear();
            undo.clear();
        });
    }

    private static int depth(CommandContext<CommandSourceStack> c) {
        return IntegerArgumentType.getInteger(c, "depth");
    }

    private static BlockState block(CommandContext<CommandSourceStack> c, String name) {
        return BlockStateArgument.getBlock(c, name).getState();
    }

    private int build(CommandContext<CommandSourceStack> c, int depth, BlockState body,
                      BlockState top, int size) throws CommandSyntaxException {
        CommandSourceStack source = c.getSource();
        ServerPlayer player = source.getPlayerOrException();
        ServerLevel level = source.getLevel();
        String text = StringArgumentType.getString(c, "text");

        if (!queue.isEmpty()) {
            source.sendFailure(Component.literal("Wait, pehla build abhi chal raha hai."));
            return 0;
        }
        if (text.length() > 10) {
            source.sendFailure(Component.literal("Maximum 10 characters."));
            return 0;
        }

        List<int[]> cells = raster(text, size);
        int width = 0;
        for (int[] cell : cells) width = Math.max(width, cell[0] + 1);

        Direction forward = player.getDirection();
        Direction right = forward.getClockWise();
        // Number ka niche wala hissa player ke 6 block aage, beech mein centred
        BlockPos origin = player.blockPosition().relative(forward, 6).relative(right, -width / 2);

        List<Change> old = new ArrayList<>();
        for (int y = 0; y < depth; y++) {
            BlockState state = (top != null && y == depth - 1) ? top : body;
            for (int[] cell : cells) {
                BlockPos pos = origin.relative(right, cell[0]).relative(forward, cell[1]).above(y);
                if (level.isOutsideBuildHeight(pos)) continue;
                old.add(new Change(level, pos, level.getBlockState(pos)));
                queue.add(new Change(level, pos, state));
            }
        }
        undo.put(player.getUUID(), old);
        int count = old.size();
        source.sendSuccess(() -> Component.literal("Building " + text + " (" + count + " blocks)"), false);
        return count;
    }

    /** Real bold font ki shape ko blocks mein badalta hai. {x = right, z = aage} */
    private static List<int[]> raster(String text, int size) {
        Font font = new Font(Font.DIALOG, Font.BOLD, 100);
        FontRenderContext frc = new FontRenderContext(null, false, false);
        double scale = size / font.createGlyphVector(frc, "H").getVisualBounds().getHeight();
        int gap = Math.max(2, size / 8);

        List<int[]> cells = new ArrayList<>();
        int startX = 0;
        for (char ch : text.toCharArray()) {
            Shape glyph = font.createGlyphVector(frc, String.valueOf(ch)).getOutline();
            Shape shape = AffineTransform.getScaleInstance(scale, scale).createTransformedShape(glyph);
            Rectangle2D b = shape.getBounds2D();
            int w = (int) Math.ceil(b.getWidth());
            int below = (int) Math.ceil(b.getMaxY());
            int above = (int) Math.ceil(-b.getMinY());
            for (int x = 0; x < w; x++) {
                for (int y = -above; y < below; y++) {
                    if (shape.contains(b.getX() + x + 0.5, y + 0.5)) {
                        cells.add(new int[]{startX + x, -y - 1});
                    }
                }
            }
            startX += w + gap;
        }
        return cells;
    }

    private int undo(CommandContext<CommandSourceStack> c) throws CommandSyntaxException {
        ServerPlayer player = c.getSource().getPlayerOrException();
        if (!queue.isEmpty()) {
            c.getSource().sendFailure(Component.literal("Build khatam hone do, phir undo karo."));
            return 0;
        }
        List<Change> old = undo.remove(player.getUUID());
        if (old == null) {
            c.getSource().sendFailure(Component.literal("Undo karne ko kuch nahi hai."));
            return 0;
        }
        for (int i = old.size() - 1; i >= 0; i--) queue.add(old.get(i));
        c.getSource().sendSuccess(() -> Component.literal("Undo ho raha hai"), false);
        return old.size();
    }
}
