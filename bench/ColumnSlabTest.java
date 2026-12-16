package dev.winter.seedlod.client;

import dev.winter.seedlod.gen.Tile;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Random;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Run through checkMesh. A cached slab must answer every read exactly like the generated tiles. */
final class ColumnSlabTest {
	private static final int SIDE = SurfaceMesh.SIDE;

	static void run() throws ReflectiveOperationException {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		BlockState rock = Blocks.STONE.defaultBlockState();
		BlockState[] mix = {null, rock, Blocks.DIRT.defaultBlockState(), Blocks.GRASS_BLOCK.defaultBlockState(),
			Blocks.WATER.defaultBlockState(), Blocks.OAK_LEAVES.defaultBlockState(), Blocks.SNOW.defaultBlockState()};
		for (int lvl = 0; lvl <= 4; lvl++) {
			check(lvl, rock, mix, false);
			check(lvl, rock, mix, true);
		}
		System.out.println("Column slab checks passed");
	}

	static final Holder<Biome>[] HOLDERS = holders(300);

	@SuppressWarnings("unchecked")
	private static Holder<Biome>[] holders(int count) {
		Holder<Biome>[] holders = new Holder[count];
		for (int i = 0; i < count; i++) holders[i] = (Holder<Biome>) (Holder<?>) Holder.direct(i);
		return holders;
	}

	private static void check(int lvl, BlockState rock, BlockState[] mix, boolean wide) throws ReflectiveOperationException {
		Tile[] group = group(lvl, rock, mix, wide, new Random(7 + lvl * 2 + (wide ? 1 : 0)));
		ColumnSlab slab = new ColumnSlab.Builder().build(group, rock);
		if (slab.lvl != lvl || slab.voxelX != group[0].voxelX || slab.voxelZ != group[0].voxelZ || slab.voxelMinY != group[0].voxelMinY)
			throw new AssertionError("origin");
		int voxelsY = group[0].voxelsY;
		for (int cell = 0; cell < SurfaceMesh.CELLS; cell++) {
			int x = cell % SIDE, z = cell / SIDE;
			Tile tile = group[x / Tile.SIZE + 2 * (z / Tile.SIZE)];
			int col = x % Tile.SIZE + z % Tile.SIZE * Tile.SIZE;
			if (slab.top(cell) != tile.columnTop(col)) throw new AssertionError("top " + cell);
			if (slab.biome(cell) != tile.biomes[col]) throw new AssertionError("biome " + cell);
			int solid = slab.rockTop(cell);
			if (solid != tile.columnRockTop(col) && solid != -1) throw new AssertionError("rock " + cell);
			for (int y = 0; y < voxelsY; y++) {
				if (slab.state(cell, y) != tile.states[col * voxelsY + y]) throw new AssertionError("state " + cell + " " + y);
			}
		}
	}

	/** Random columns: some empty, some with a broken interior, and over 256 states and biomes when wide. */
	static Tile[] group(int lvl, BlockState rock, BlockState[] mix, boolean wide, Random random) throws ReflectiveOperationException {
		int voxelMinY = Math.floorDiv(-64, 1 << lvl), voxelsY = Math.ceilDiv(384, 1 << lvl);
		Constructor<Tile> make = Tile.class.getDeclaredConstructor(int.class, int.class, int.class, int.class, int.class);
		make.setAccessible(true);
		Field colTop = Tile.class.getDeclaredField("colTop"), rockTop = Tile.class.getDeclaredField("rockTop");
		colTop.setAccessible(true);
		rockTop.setAccessible(true);
		var all = BlockStates.all(wide, mix);
		Holder<Biome>[] holders = HOLDERS;
		Tile[] group = new Tile[4];
		for (int t = 0; t < 4; t++) {
			Tile tile = group[t] = make.newInstance(lvl, 10 + (t & 1), -3 + (t >> 1), voxelMinY, voxelsY);
			int[] tops = (int[]) colTop.get(tile), rocks = (int[]) rockTop.get(tile);
			for (int col = 0; col < Tile.SIZE * Tile.SIZE; col++) {
				int base = col * voxelsY;
				int top = random.nextInt(8) == 0 ? -1 : random.nextInt(voxelsY);
				int solid = top < 0 ? -1 : random.nextInt(4) == 0 ? -1 : random.nextInt(top + 1) - 1;
				// A broken interior whose top isn't rock must be copied in full.
				boolean broken = solid >= 0 && random.nextInt(20) == 0;
				for (int y = 0; y <= top; y++) {
					tile.states[base + y] = y <= solid && !(broken && y == solid) ? rock : all[random.nextInt(all.length)];
				}
				tops[col] = top;
				rocks[col] = solid;
				tile.biomes[col] = holders[random.nextInt(wide ? holders.length : 7)];
				tile.tints[col] = holders[random.nextInt(wide ? holders.length : 7)];
			}
		}
		return group;
	}

	static final class BlockStates {
		static BlockState[] all(boolean wide, BlockState[] mix) {
			if (!wide) return mix;
			var states = Blocks.REDSTONE_WIRE.getStateDefinition().getPossibleStates();
			var out = states.toArray(new BlockState[states.size() + 1]);
			out[states.size()] = null;
			return out;
		}
	}
}
