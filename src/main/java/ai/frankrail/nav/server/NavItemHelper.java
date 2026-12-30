package ai.frankrail.nav.server;

import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtString;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

/**
 * Adventure-safe handheld 「出行导航仪」 compass item factory and matcher.
 */
public final class NavItemHelper {

	public static final String NAV_ITEM_TAG = "frankrail_nav_item";

	private NavItemHelper() {
	}

	public static ItemStack createNavItem() {
		ItemStack stack = new ItemStack(Items.COMPASS, 1);
		NbtCompound nbt = stack.getOrCreateNbt();
		nbt.putBoolean(NAV_ITEM_TAG, true);

		NbtCompound display = nbt.getCompound("display");
		Text title = Text.literal("出行导航仪").setStyle(
				Style.EMPTY.withColor(Formatting.AQUA).withBold(true).withItalic(false));
		display.putString("Name", Text.Serializer.toJson(title));

		NbtList lore = new NbtList();
		lore.add(NbtString.of(Text.Serializer.toJson(
				Text.literal("右键打开全城出行导航菜单").setStyle(Style.EMPTY.withColor(Formatting.GRAY).withItalic(false)))));
		lore.add(NbtString.of(Text.Serializer.toJson(
				Text.literal("支持驾车、步行与公共交通联运指引").setStyle(Style.EMPTY.withColor(Formatting.DARK_AQUA).withItalic(false)))));
		display.put("Lore", lore);
		nbt.put("display", display);
		return stack;
	}

	public static boolean isNavItem(ItemStack stack) {
		if (stack == null || stack.isEmpty() || !stack.isOf(Items.COMPASS)) {
			return false;
		}
		NbtCompound nbt = stack.getNbt();
		return nbt != null && nbt.getBoolean(NAV_ITEM_TAG);
	}

	public static boolean hasNavItem(ServerPlayerEntity player) {
		var inv = player.getInventory();
		for (int i = 0; i < inv.size(); i++) {
			if (isNavItem(inv.getStack(i))) {
				return true;
			}
		}
		return false;
	}

	public static boolean giveNavItem(ServerPlayerEntity player) {
		if (hasNavItem(player)) {
			return false;
		}
		ItemStack item = createNavItem();
		if (!player.getInventory().insertStack(item)) {
			player.dropItem(item, false);
		}
		return true;
	}
}
