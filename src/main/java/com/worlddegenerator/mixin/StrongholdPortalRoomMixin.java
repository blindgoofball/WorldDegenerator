package com.worlddegenerator.mixin;

import net.minecraft.world.level.levelgen.structure.structures.StrongholdPieces;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The end portal room remembers its silverfish spawner as placed, the same way chests are remembered (see
 * DesertPyramidPieceMixin). The spawner is only placed inside the chunk being generated, so this is safe.
 */
@Mixin(StrongholdPieces.PortalRoom.class)
abstract class StrongholdPortalRoomMixin {
	@Shadow private boolean hasPlacedSpawner;

	@Inject(method = "postProcess", at = @At("HEAD"))
	private void worlddegenerator$forgetPlacedSpawner(CallbackInfo ci) {
		this.hasPlacedSpawner = false;
	}
}
