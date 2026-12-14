package dev.winter.seedlod.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.winter.seedlod.gen.Hooks;
import dev.winter.seedlod.gen.WorldgenView;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.pools.SinglePoolElement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.JigsawBlockInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(SinglePoolElement.class)
abstract class SinglePoolElementMixin {
	// The placer tries many rotations at the origin before choosing a piece. Palette selection there is
	// deterministic. Cache only the unshuffled connectors so vanilla still consumes exactly the same RNG.
	@WrapOperation(method = "getShuffledJigsawBlocks", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplate;getJigsaws(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/Rotation;)Ljava/util/List;"))
	private List<JigsawBlockInfo> seedlod$connectors(StructureTemplate template, BlockPos pos, Rotation rotation,
		Operation<List<JigsawBlockInfo>> original) {
		if (pos == BlockPos.ZERO && Hooks.current() instanceof WorldgenView view && view.structures != null) {
			return view.structures.connectors(template, rotation, () -> original.call(template, pos, rotation));
		}
		return original.call(template, pos, rotation);
	}
}
