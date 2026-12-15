package com.worlddegenerator.mixin;

import net.minecraft.world.level.levelgen.structure.structures.StrongholdPieces;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Stronghold chest corridors remember their chest as placed. See DesertPyramidPieceMixin. */
@Mixin(StrongholdPieces.ChestCorridor.class)
abstract class StrongholdChestCorridorMixin {
	@Shadow private boolean hasPlacedChest;

	@Inject(method = "postProcess", at = @At("HEAD"))
	private void worlddegenerator$forgetPlacedChest(CallbackInfo ci) {
		this.hasPlacedChest = false;
	}
}
