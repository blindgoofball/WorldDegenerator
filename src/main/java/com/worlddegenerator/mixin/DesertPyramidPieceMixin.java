package com.worlddegenerator.mixin;

import net.minecraft.world.level.levelgen.structure.structures.DesertPyramidPiece;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;

/**
 * The pyramid remembers which of its four chests it has placed, and that memory is saved with the structure in
 * the chunk where the structure starts. When a chunk holding a chest is degenerated but the start chunk is kept,
 * the regenerated chunk would skip the chest. Placing a chest already checks that it is inside the chunk being
 * generated and that no chest is there yet, so forgetting the flags before each chunk is placed is safe.
 */
@Mixin(DesertPyramidPiece.class)
abstract class DesertPyramidPieceMixin {
	@Shadow @Final private boolean[] hasPlacedChest;

	@Inject(method = "postProcess", at = @At("HEAD"))
	private void worlddegenerator$forgetPlacedChests(CallbackInfo ci) {
		Arrays.fill(this.hasPlacedChest, false);
	}
}
