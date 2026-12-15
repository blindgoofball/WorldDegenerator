package com.worlddegenerator.mixin;

import net.minecraft.world.level.levelgen.structure.structures.NetherFortressPieces;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Fortress corridors roll at creation whether they get a chest, then clear that flag once the chest is placed, so
 * a degenerated chunk would come back without it. Keep the flag set instead. The chest is still only placed in the
 * chunk being generated and never on top of an existing chest. Flags already cleared in existing worlds can't be
 * recovered; those chests return only if the fortress's start chunk is degenerated too.
 */
@Mixin(NetherFortressPieces.CastleSmallCorridorRightTurnPiece.class)
abstract class NetherFortressRightTurnMixin {
	@Redirect(method = "postProcess", at = @At(value = "FIELD", opcode = Opcodes.PUTFIELD,
		target = "Lnet/minecraft/world/level/levelgen/structure/structures/NetherFortressPieces$CastleSmallCorridorRightTurnPiece;isNeedingChest:Z"))
	private void worlddegenerator$keepNeedingChest(NetherFortressPieces.CastleSmallCorridorRightTurnPiece piece, boolean value) {
		// Intentionally left set.
	}
}
