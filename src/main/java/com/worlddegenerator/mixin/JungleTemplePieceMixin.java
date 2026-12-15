package com.worlddegenerator.mixin;

import net.minecraft.world.level.levelgen.structure.structures.JungleTemplePiece;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Same problem as the desert pyramid: chests and arrow dispensers are remembered as placed. See DesertPyramidPieceMixin. */
@Mixin(JungleTemplePiece.class)
abstract class JungleTemplePieceMixin {
	@Shadow private boolean placedMainChest;
	@Shadow private boolean placedHiddenChest;
	@Shadow private boolean placedTrap1;
	@Shadow private boolean placedTrap2;

	@Inject(method = "postProcess", at = @At("HEAD"))
	private void worlddegenerator$forgetPlacedChests(CallbackInfo ci) {
		this.placedMainChest = false;
		this.placedHiddenChest = false;
		this.placedTrap1 = false;
		this.placedTrap2 = false;
	}
}
