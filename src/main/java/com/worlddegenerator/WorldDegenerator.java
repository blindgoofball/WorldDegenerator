package com.worlddegenerator;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class WorldDegenerator implements ModInitializer {
	public static final String MOD_ID = "worlddegenerator";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
			dispatcher.register(Commands.literal("degenerate")
				.executes(ctx -> {
					ctx.getSource().sendSuccess(() -> Component.literal("World Degenerator: not implemented yet"), false);
					return 1;
				})));
		LOGGER.info("World Degenerator loaded");
	}
}
