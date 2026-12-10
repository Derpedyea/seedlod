package dev.winter.seedlod.gen;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.condition.AbovePreliminarySurfaceCondition;
import net.minecraft.world.level.levelgen.material.condition.BiomeCondition;
import net.minecraft.world.level.levelgen.material.condition.ConditionEvaluator;
import net.minecraft.world.level.levelgen.material.condition.HoleCondition;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.condition.NotCondition;
import net.minecraft.world.level.levelgen.material.condition.SteepCondition;
import net.minecraft.world.level.levelgen.material.condition.StoneDepthCondition;
import net.minecraft.world.level.levelgen.material.condition.VerticalGradientCondition;
import net.minecraft.world.level.levelgen.material.condition.WaterCondition;
import net.minecraft.world.level.levelgen.material.condition.YCondition;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.ConditionRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;
import net.minecraft.world.level.levelgen.placement.CaveSurface;
import org.jspecify.annotations.Nullable;

/**
 * Specializes, constant-folds, and inline-compiles a dimension's {@link MaterialRule} AST per {@link Holder Biome}.
 *
 * <p>Collapses {@link BiomeCondition} and {@link NotCondition} per biome, and compiles standard conditions/rules
 * directly onto a mutable {@link EvalState} with zero {@code LazyYCondition} stamp checks, zero {@code invokedynamic}
 * lambda chains, and zero {@code MaterialRuleContext.updateXZ/updateY} calls for biomes that don't require vanilla
 * noise/temperature/badlands context. Unknown or modded rules fall back seamlessly to vanilla's compiled evaluator.
 */
final class FastMaterialRules {
	private static final FastRule EMPTY_FAST = s -> null;

	/** Mutable per-thread column/voxel state read directly by compiled {@link FastRule} nodes. */
	static final class EvalState {
		final MaterialRuleContext vanillaCtx;
		final @Nullable FastSurfaceSampler fastSurface;
		int blockX, blockY, blockZ;
		int gradX, gradZ;
		int surfaceDepth;
		int depthAbove, depthBelow, waterHeight;
		private boolean minSurfaceComputed;
		private int minSurfaceLevel;

		EvalState(MaterialRuleContext vanillaCtx, @Nullable FastSurfaceSampler fastSurface) {
			this.vanillaCtx = vanillaCtx;
			this.fastSurface = fastSurface;
		}

		void setXZ(int x, int z, int gradX, int gradZ, int surfaceDepth) {
			this.blockX = x;
			this.blockZ = z;
			this.gradX = gradX;
			this.gradZ = gradZ;
			this.surfaceDepth = surfaceDepth;
			this.minSurfaceComputed = false;
		}

		void setY(int depthAbove, int depthBelow, int waterHeight, int blockY) {
			this.depthAbove = depthAbove;
			this.depthBelow = depthBelow;
			this.waterHeight = waterHeight;
			this.blockY = blockY;
		}

		int minSurfaceLevel() {
			if (!this.minSurfaceComputed) {
				this.minSurfaceComputed = true;
				if (this.fastSurface != null) {
					this.minSurfaceLevel = Mth.floor(this.fastSurface.preliminarySurfaceLevel(this.blockX, this.blockZ)) + this.surfaceDepth - 8;
				} else {
					this.minSurfaceLevel = this.vanillaCtx.getMinSurfaceLevel();
				}
			}
			return this.minSurfaceLevel;
		}
	}

	@FunctionalInterface
	interface FastRule {
		@Nullable BlockState apply(EvalState s);
	}

	@FunctionalInterface
	private interface FastCond {
		boolean test(EvalState s);
	}

	record CompiledBiome(FastRule rule, boolean needsVanillaContext) {
	}

	private enum ConstBool {
		TRUE, FALSE, DYNAMIC
	}

	private final MaterialRule root;
	private final MaterialRuleContext context;
	private final WorldgenView view;
	private final boolean fastSurface;
	private final Map<Holder<Biome>, CompiledBiome> lodCache = new IdentityHashMap<>();
	private final Map<Holder<Biome>, CompiledBiome> fullCache = new IdentityHashMap<>();

	FastMaterialRules(MaterialRule root, MaterialRuleContext context, WorldgenView view, boolean fastSurface) {
		this.root = root;
		this.context = context;
		this.view = view;
		this.fastSurface = fastSurface;
	}

	CompiledBiome forBiome(Holder<Biome> biome, boolean skipOreVeins) {
		Map<Holder<Biome>, CompiledBiome> cache = skipOreVeins ? this.lodCache : this.fullCache;
		CompiledBiome compiled = cache.get(biome);
		if (compiled != null) return compiled;
		MaterialRule pruned = pruneRule(this.root, biome, skipOreVeins);
		if (pruned == null) {
			compiled = new CompiledBiome(EMPTY_FAST, false);
		} else {
			boolean[] needsVanilla = {false};
			FastRule fast = compileRule(pruned, needsVanilla);
			compiled = new CompiledBiome(fast, needsVanilla[0]);
		}
		cache.put(biome, compiled);
		return compiled;
	}

	private FastRule compileRule(MaterialRule rule, boolean[] needsVanilla) {
		while (rule instanceof MaterialRule.HolderHolder(var h)) rule = h.value();
		if (rule instanceof BlockRule br) {
			BlockState state = br.resultState();
			return s -> state;
		}
		if (rule instanceof ConditionRule cr) {
			// Flatten chains of nested ConditionRule(c1, ConditionRule(c2, ...)) to cut lambda dispatch depth!
			List<FastCond> conds = new ArrayList<>(4);
			MaterialRule cur = cr;
			while (cur instanceof ConditionRule nested) {
				conds.add(compileCond(nested.ifTrue(), needsVanilla));
				cur = nested.thenRun();
				while (cur instanceof MaterialRule.HolderHolder(var h)) cur = h.value();
			}
			FastRule then = compileRule(cur, needsVanilla);
			int cn = conds.size();
			if (cn == 1) {
				FastCond c0 = conds.get(0);
				return s -> c0.test(s) ? then.apply(s) : null;
			}
			if (cn == 2) {
				FastCond c0 = conds.get(0), c1 = conds.get(1);
				return s -> (c0.test(s) && c1.test(s)) ? then.apply(s) : null;
			}
			if (cn == 3) {
				FastCond c0 = conds.get(0), c1 = conds.get(1), c2 = conds.get(2);
				return s -> (c0.test(s) && c1.test(s) && c2.test(s)) ? then.apply(s) : null;
			}
			FastCond[] arr = conds.toArray(new FastCond[0]);
			return s -> {
				for (FastCond c : arr) if (!c.test(s)) return null;
				return then.apply(s);
			};
		}
		if (rule instanceof SequenceRule sr) {
			List<MaterialRule> list = sr.sequence();
			int n = list.size();
			if (n == 0) return EMPTY_FAST;
			if (n == 1) return compileRule(list.getFirst(), needsVanilla);
			FastRule[] arr = new FastRule[n];
			for (int i = 0; i < n; i++) arr[i] = compileRule(list.get(i), needsVanilla);
			if (n == 2) {
				FastRule r0 = arr[0], r1 = arr[1];
				return s -> {
					BlockState b = r0.apply(s);
					return b != null ? b : r1.apply(s);
				};
			}
			return s -> {
				for (FastRule r : arr) {
					BlockState b = r.apply(s);
					if (b != null) return b;
				}
				return null;
			};
		}
		// Fallback (BandlandsRule, OreVeinRule in Fingerprint, or custom modded MaterialRule).
		needsVanilla[0] = true;
		RuleEvaluator vanilla = rule.compile(this.context);
		return s -> vanilla.tryApply(s.blockX, s.blockY, s.blockZ);
	}

	private FastCond compileCond(MaterialCondition cond, boolean[] needsVanilla) {
		while (cond instanceof MaterialCondition.HolderHolder(var h)) cond = h.value();
		if (cond instanceof NotCondition nc) {
			FastCond inner = compileCond(nc.target(), needsVanilla);
			return s -> !inner.test(s);
		}
		if (cond instanceof AbovePreliminarySurfaceCondition) {
			if (this.view.randomState.surfaceSystem().preliminarySurfaceFunction() == null) {
				needsVanilla[0] = true;
				ConditionEvaluator vanilla = cond.compile(this.context);
				return s -> vanilla.test();
			}
			// Without a FastSurfaceSampler the level comes from the vanilla context, which has to be on this column.
			if (!this.fastSurface) needsVanilla[0] = true;
			return s -> s.blockY >= s.minSurfaceLevel();
		}
		if (cond instanceof StoneDepthCondition sd && sd.secondaryDepthRange() == 0) {
			boolean ceiling = sd.surfaceType() == CaveSurface.CEILING;
			int baseThreshold = 1 + sd.offset();
			boolean addSurface = sd.addSurfaceDepth();
			if (!ceiling && !addSurface) return s -> s.depthAbove <= baseThreshold;
			if (!ceiling) return s -> s.depthAbove <= baseThreshold + s.surfaceDepth;
			if (!addSurface) return s -> s.depthBelow <= baseThreshold;
			return s -> s.depthBelow <= baseThreshold + s.surfaceDepth;
		}
		if (cond instanceof WaterCondition wc) {
			int off = wc.offset();
			int mul = wc.surfaceDepthMultiplier();
			boolean addStone = wc.addStoneDepth();
			if (!addStone && mul == 0) {
				return s -> s.waterHeight == Integer.MIN_VALUE || s.blockY >= s.waterHeight + off;
			}
			return s -> s.waterHeight == Integer.MIN_VALUE
				|| s.blockY + (addStone ? s.depthAbove : 0) >= s.waterHeight + off + s.surfaceDepth * mul;
		}
		if (cond instanceof YCondition yc) {
			int anchorY = yc.anchor().resolveY(this.view.genContext);
			int mul = yc.surfaceDepthMultiplier();
			boolean addStone = yc.addStoneDepth();
			if (!addStone && mul == 0) return s -> s.blockY >= anchorY;
			return s -> s.blockY + (addStone ? s.depthAbove : 0) >= anchorY + s.surfaceDepth * mul;
		}
		if (cond instanceof SteepCondition) {
			return s -> s.gradX <= -4 || s.gradZ >= 4;
		}
		if (cond instanceof HoleCondition) {
			return s -> s.surfaceDepth <= 0;
		}
		if (cond instanceof VerticalGradientCondition vg) {
			int trueAt = vg.trueAtAndBelow().resolveY(this.view.genContext);
			int falseAt = vg.falseAtAndAbove().resolveY(this.view.genContext);
			PositionalRandomFactory rf = this.view.randomState.getOrCreateRandomFactory(vg.randomName());
			return s -> {
				int y = s.blockY;
				if (y <= trueAt) return true;
				if (y >= falseAt) return false;
				double prob = Mth.map(y, trueAt, falseAt, 1.0, 0.0);
				return rf.at(s.blockX, y, s.blockZ).nextFloat() < prob;
			};
		}
		// Fallback (NoiseThresholdCondition, TemperatureCondition, secondaryDepthRange != 0, or custom mod condition).
		needsVanilla[0] = true;
		ConditionEvaluator vanilla = cond.compile(this.context);
		return s -> vanilla.test();
	}

	private static ConstBool evalConst(MaterialCondition cond, Holder<Biome> biome) {
		while (cond instanceof MaterialCondition.HolderHolder(var h)) cond = h.value();
		if (cond instanceof BiomeCondition bc) {
			return bc.biomes().contains(biome) ? ConstBool.TRUE : ConstBool.FALSE;
		}
		if (cond instanceof NotCondition nc) {
			return switch (evalConst(nc.target(), biome)) {
				case TRUE -> ConstBool.FALSE;
				case FALSE -> ConstBool.TRUE;
				case DYNAMIC -> ConstBool.DYNAMIC;
			};
		}
		return ConstBool.DYNAMIC;
	}

	private static @Nullable MaterialRule pruneRule(MaterialRule rule, Holder<Biome> biome, boolean skipOreVeins) {
		while (rule instanceof MaterialRule.HolderHolder(var h)) rule = h.value();
		if (skipOreVeins && rule instanceof OreVeinRule) return null;
		if (rule instanceof ConditionRule cr) {
			ConstBool c = evalConst(cr.ifTrue(), biome);
			if (c == ConstBool.FALSE) return null;
			MaterialRule then = pruneRule(cr.thenRun(), biome, skipOreVeins);
			if (then == null) return null;
			return c == ConstBool.TRUE ? then : new ConditionRule(cr.ifTrue(), then);
		}
		if (rule instanceof SequenceRule sr) {
			List<MaterialRule> flat = new ArrayList<>();
			for (MaterialRule child : sr.sequence()) {
				MaterialRule pruned = pruneRule(child, biome, skipOreVeins);
				if (pruned == null) continue;
				if (pruned instanceof SequenceRule nested) flat.addAll(nested.sequence());
				else flat.add(pruned);
			}
			if (flat.isEmpty()) return null;
			if (flat.size() == 1) return flat.getFirst();
			return new SequenceRule(List.copyOf(flat));
		}
		return rule;
	}
}
