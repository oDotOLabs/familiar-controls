package familiar.controls.client;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.BoolArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.network.chat.Component;

public class FamiliarControlsClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, context) -> {
			dispatcher.register(ClientCommands.literal("famctrl")
				.then(ClientCommands.argument("enabled", BoolArgumentType.bool())
					.executes(ctx -> {
						boolean enabled = BoolArgumentType.getBool(ctx, "enabled");
						ModState.enabled = enabled;
						ctx.getSource().sendFeedback(Component.literal(
							"Familiar Controls: " + (enabled ? "ON" : "OFF")));
						return Command.SINGLE_SUCCESS;
					})));
		});
	}
}
