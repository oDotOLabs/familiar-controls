package familiar.controls.client.mixin;

import familiar.controls.client.ModState;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 熟悉控制方案：左鍵＝主手＋場景優先，右鍵＝只輸出到副手。
 *
 * 主邏輯：左鍵只輸出到主手，右鍵只輸出到副手，沒有任何跨手 fallback。
 *
 * 程式碼實際流程（不是體感優先級）：
 *   - 主手為純蓄力物品（弓、食物、盾）：按下時就依序嘗試
 *     實體 interact → 方塊 useItemOn → useItem；有動作就攔下原版攻擊。
 *     若因此進入 isUsingItem，改為左鍵蓄力、放開時 releaseUsingItem。
 *   - 主手為「可近戰＋可蓄力」的雙模式物品（三叉戟、矛，用 DataComponents 通用判定，
 *     不寫物品 ID）：按下只記 pending，超過門檻才 useItem 開始蓄力；短按放開則走近戰。
 *   - 其它物品 + 實體／空氣：按下時嘗試 interact → useItem；都 PASS 才讓原版攻擊。
 *   - 其它物品 + 非空氣方塊：按下時只記 pending；放開時嘗試 useItemOn → useItem；
 *     都沒有動作就補一次原版攻擊，讓短按仍有揮擊／挖掘一下。長按超過門檻則開始挖掘。
 *
 * 設計取捨：
 * 1. 拴繩結被拿起是原版實體交互本身的結果，不是跨手 fallback，刻意保留
 *    （才能同時保留副手放置方塊）。
 * 2. GUI／overlay 開啟時 handleKeybinds 不會執行，必須在 tick 主動清狀態，
 *    否則關掉箱子後會補一次「放開左鍵」把箱子重開。
 * 3. /famctrl false 時所有注入直接放行原版行為，並清掉殘留的 pending／charging。
 * 4. 蹲下時左鍵（主手）只保留放置／摧毀／攻擊：仿 vanilla 的 suppressUsingBlock，
 *    跳過 entity interact 與 useItem，方塊 useItemOn 本身在蹲下時也只會放置。
 * 5. 雙模式物品的長按使用仍受物品自身門檻限制（三叉戟原版要 10 tick 才投出），
 *    150–500ms 放開不會投出也不會近戰，刻意接受原版語意。
 * 6. 方塊交互成功（開箱等）後用 suppressDestroy 擋住同一次按壓的原版挖掘，
 *    放開左鍵或開啟 GUI 才解除，避免一邊開箱一邊挖箱子。
 */
@Mixin(Minecraft.class)
public abstract class MinecraftMixin {

	/** 從短按轉為長按的門檻，150ms 約等於 3 tick；用牆鐘時間是為了不受 tick rate 影響。 */
	private static final long HOLD_THRESHOLD_MS = 150;

	/** 左鍵已壓下但還沒決定要短按使用還是長按。 */
	@Unique
	private boolean familiar$pending = false;
	/** 這次 pending 是否來自雙模式物品：長按要改為蓄力而不是挖掘。 */
	@Unique
	private boolean familiar$pendingTimedUse = false;
	/** pending 的起始時間。 */
	@Unique
	private long familiar$pendingSince = 0L;
	/** 門檻到了要手動呼叫 startAttack() 時，避免被自己的 HEAD 注入再攔一次。 */
	@Unique
	private boolean familiar$bypass = false;
	/** 左鍵正在幫主手物品蓄力；用來讓原版以為右鍵仍按著。 */
	@Unique
	private boolean familiar$charging = false;
	/** 本次按下已經對方塊產生交互（例如開箱）；按住不放時不能再讓原版接著挖掘。 */
	@Unique
	private boolean familiar$suppressDestroy = false;

	/** 與原版 startUseItem 一致：用過之後延遲連續使用，避免同 tick 重複觸發。 */
	@Shadow
	private int rightClickDelay;

	@Shadow
	protected abstract boolean startAttack();

	/** 只有非空氣方塊才算「方塊目標」；實體和空氣走場景優先／原版攻擊。 */
	@Unique
	private static boolean familiar$targetsBlock(Minecraft mc) {
		if (mc.level == null || mc.hitResult == null) {
			return false;
		}
		if (mc.hitResult.getType() != HitResult.Type.BLOCK) {
			return false;
		}
		BlockHitResult hit = (BlockHitResult) mc.hitResult;
		return !mc.level.getBlockState(hit.getBlockPos()).isAir();
	}

	/**
	 * 只檢查主手，副手物品絕不能影響左鍵（副手食物導致鏟子／水桶／劍失效就是這個原因）。
	 * 用 getUseDuration > 0 當通用判據，讓弓、盾、食物、十字弓與模組物品自動適用，不寫物品特例。
	 */
	@Unique
	private static boolean familiar$hasChargeableItem(Minecraft mc) {
		if (mc.player == null) {
			return false;
		}
		ItemStack stack = mc.player.getItemInHand(InteractionHand.MAIN_HAND);
		return !stack.isEmpty() && stack.getUseDuration(mc.player) > 0;
	}

	/**
	 * 通用判斷「這把可蓄力物品同時也能近戰」，不列物品 ID：
	 * 三叉戟有 WEAPON/TOOL，矛有 KINETIC_WEAPON/PIERCING_WEAPON/ATTACK_RANGE。
	 * 弓、食物、盾都沒有這些 component，因此維持原本的按下即使用。
	 */
	@Unique
	private static boolean familiar$canMelee(Minecraft mc) {
		if (mc.player == null) {
			return false;
		}
		ItemStack stack = mc.player.getItemInHand(InteractionHand.MAIN_HAND);
		return stack.has(DataComponents.WEAPON)
			|| stack.has(DataComponents.TOOL)
			|| stack.has(DataComponents.KINETIC_WEAPON)
			|| stack.has(DataComponents.PIERCING_WEAPON)
			|| stack.has(DataComponents.ATTACK_RANGE);
	}

	/**
	 * 主手限定的通用「使用」入口，順序刻意模仿原版 startUseItem 並回傳是否真的產生交互：
	 * 實體 interact → 方塊 useItemOn（內部依序是 blockState.useItemOn 場景交互、
	 * 空手時的 TryEmptyHandInteraction → useWithoutItem 開箱／界伏盒、itemStack.useOn 放置）
	 * → useItem（物品作用：瞬間使用、蓄力）。
	 * allowUseItem=false 時只做到 useItemOn 為止，讓雙模式物品的短按不會誤進蓄力。
	 * Fail 直接放棄、不落到 useItem；只有 SwingSource.CLIENT 才揮手，避免用戶端+伺服器重複動作。
	 * 蹲下時比照 vanilla 的 suppressUsingBlock：略過 entity interact 與 useItem，
	 * 方塊 useItemOn 在蹲下時原版本身就只會放置，不會開箱／拉桿。
	 */
	@Unique
	private boolean familiar$tryUseMainHand(Minecraft mc, boolean allowUseItem) {
		if (mc.player == null || mc.gameMode == null || mc.level == null
			|| mc.player.isUsingItem() || mc.player.isHandsBusy()) {
			return false;
		}
		boolean sneaking = mc.player.isSecondaryUseActive();
		ItemStack stack = mc.player.getItemInHand(InteractionHand.MAIN_HAND);
		if (!stack.isEmpty() && !stack.isItemEnabled(mc.level.enabledFeatures())) {
			return false;
		}
		if (mc.gameMode.isDestroying()) {
			mc.gameMode.stopDestroyBlock();
		}
		this.rightClickDelay = 4;

		if (mc.hitResult != null) {
			if (mc.hitResult.getType() == HitResult.Type.ENTITY && !sneaking) {
				EntityHitResult entityHit = (EntityHitResult) mc.hitResult;
				Entity entity = entityHit.getEntity();
				if (!mc.level.getWorldBorder().isWithinBounds(entity.blockPosition())) {
					return false;
				}
				InteractionResult result = mc.gameMode.interact(mc.player, entity, entityHit, InteractionHand.MAIN_HAND);
				if (result instanceof InteractionResult.Success success) {
					if (success.swingSource() == InteractionResult.SwingSource.CLIENT) {
						mc.player.swing(InteractionHand.MAIN_HAND);
					}
					return true;
				}
			} else if (familiar$targetsBlock(mc)) {
				BlockHitResult blockHit = (BlockHitResult) mc.hitResult;
				InteractionResult result = mc.gameMode.useItemOn(mc.player, InteractionHand.MAIN_HAND, blockHit);
				if (result instanceof InteractionResult.Success success) {
					if (success.swingSource() == InteractionResult.SwingSource.CLIENT) {
						mc.player.swing(InteractionHand.MAIN_HAND);
					}
					// 開箱等交互在用戶端也回 SUCCESS，但按住不放時原版 continueAttack 會接著挖同一格。
					this.familiar$suppressDestroy = true;
					return true;
				}
				if (result instanceof InteractionResult.Fail) {
					return false;
				}
			}
		}
		// 蹲下＝純建築模式；雙模式短按只要近戰，都不能再讓主手吃東西／蓄力／觸發物品作用。
		if (sneaking || !allowUseItem) {
			return false;
		}
		return mc.gameMode.useItem(mc.player, InteractionHand.MAIN_HAND).consumesAction();
	}

	/** 右鍵（原版 startUseItem）只遍歷副手，沒有任何跨手 fallback。 */
	@Redirect(method = "startUseItem", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/InteractionHand;values()[Lnet/minecraft/world/InteractionHand;"))
	private InteractionHand[] familiar$selectedHands() {
		return ModState.enabled
			? new InteractionHand[]{InteractionHand.OFF_HAND}
			: InteractionHand.values();
	}

	/** 統一清掉 pending 狀態，避免漏掉 pendingTimedUse 造成下次長按誤判。 */
	@Unique
	private void familiar$clearPending() {
		this.familiar$pending = false;
		this.familiar$pendingTimedUse = false;
	}

	/** 手動呼叫原版 startAttack；bypass 避免被自己的 HEAD 注入再攔一次。 */
	@Unique
	private void familiar$attack(Minecraft mc, CallbackInfo ci) {
		boolean instant;
		this.familiar$bypass = true;
		try {
			instant = this.startAttack();
		} finally {
			this.familiar$bypass = false;
		}
		if (instant) {
			// 方塊已瞬間破壞，和原版 instantAttack 一樣不要再接著挖下一個。
			ci.cancel();
		}
	}

	/** 左鍵壓下的分流：雙模式等待判定 → 純蓄力 → 非方塊使用 → 方塊等待判定。 */
	@Inject(method = "startAttack", at = @At("HEAD"), cancellable = true)
	private void familiar$onStartAttack(CallbackInfoReturnable<Boolean> cir) {
		if (this.familiar$bypass || !ModState.enabled) {
			return;
		}
		Minecraft mc = (Minecraft) (Object) this;
		if (mc.player == null || mc.gameMode == null || mc.gameMode.isSpectator()) {
			return;
		}

		// triedUse 避免蓄力失敗後，非方塊分支再對同一物品呼叫一次 useItem。
		boolean triedUse = false;
		if (!mc.player.isUsingItem() && !mc.player.isSecondaryUseActive() && familiar$hasChargeableItem(mc)) {
			triedUse = true;
			if (familiar$canMelee(mc)) {
				// 三叉戟／矛：短按留給近戰，長按才進入蓄力，和方塊一樣等門檻。
				this.familiar$pending = true;
				this.familiar$pendingTimedUse = true;
				this.familiar$pendingSince = System.currentTimeMillis();
				cir.setReturnValue(false);
				return;
			}
			if (familiar$tryUseMainHand(mc, true)) {
				// 只有真的進入「使用中」才算蓄力；開箱這類 useItemOn 成功不算。
				if (mc.player.isUsingItem()) {
					this.familiar$charging = true;
				}
				cir.setReturnValue(false);
				return;
			}
		}

		if (!familiar$targetsBlock(mc)) {
			// 空氣／實體：瞬間使用型物品（終界之眼等）在這裡生效，失敗則落到原版攻擊。
			// 煙火對空氣原版 use() 回 PASS，所以照樣只是拿著，刻意不寫特例。
			if (!triedUse && familiar$tryUseMainHand(mc, true)) {
				if (mc.player.isUsingItem()) {
					this.familiar$charging = true;
				}
				cir.setReturnValue(false);
			}
			return;
		}
		// 方塊：先記下來，真正的使用延到放開時，才能和長按挖掘共存。
		this.familiar$pending = true;
		this.familiar$pendingTimedUse = false;
		this.familiar$pendingSince = System.currentTimeMillis();
		cir.setReturnValue(false);
	}

	/**
	 * ordinal 2 是 26.2 handleKeybinds 裡「!keyUse.isDown() → releaseUsingItem」的檢查。
	 * 左鍵蓄力時回傳 true，避免原版因為右鍵沒按而當 tick 就放開；ordinal 3 的連續使用檢查沒動到。
	 */
	@Redirect(method = "handleKeybinds", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/KeyMapping;isDown()Z", ordinal = 2))
	private boolean familiar$keepUseDownWhileCharging(KeyMapping mapping) {
		return (ModState.enabled && this.familiar$charging) || mapping.isDown();
	}

	/** GUI／overlay 期間 handleKeybinds 被跳過，所以在 tick 主動清掉殘留狀態。 */
	@Inject(method = "tick", at = @At("HEAD"))
	private void familiar$clearOnScreen(CallbackInfo ci) {
		Minecraft mc = (Minecraft) (Object) this;
		if (mc.gui.screen() != null || mc.gui.overlay() != null) {
			this.familiar$clearPending();
			this.familiar$charging = false;
			this.familiar$suppressDestroy = false;
		}
	}

	/** 每 tick 決定：釋放蓄力、短按使用／近戰、取消，或交給原版挖掘／蓄力。 */
	@Inject(method = "continueAttack", at = @At("HEAD"), cancellable = true)
	private void familiar$onContinueAttack(boolean down, CallbackInfo ci) {
		Minecraft mc = (Minecraft) (Object) this;
		if (!ModState.enabled) {
			this.familiar$clearPending();
			this.familiar$suppressDestroy = false;
			if (this.familiar$charging) {
				this.familiar$charging = false;
				if (mc.player != null && mc.gameMode != null && mc.player.isUsingItem()) {
					mc.gameMode.releaseUsingItem(mc.player);
				}
			}
			return;
		}
		if (this.familiar$suppressDestroy) {
			// 這次按下已經交互過（開箱等）；按住不放時不再讓原版挖掘，放開才解除。
			if (mc.options.keyAttack.isDown()) {
				ci.cancel();
				return;
			}
			this.familiar$suppressDestroy = false;
		}
		if (this.familiar$charging) {
			// 放開左鍵（或失去焦點）才釋放；威力仍由原版依 remaining ticks 計算。
			if (mc.player == null || mc.gameMode == null || !down) {
				this.familiar$charging = false;
				if (mc.player != null && mc.gameMode != null && mc.player.isUsingItem()) {
					mc.gameMode.releaseUsingItem(mc.player);
				}
			}
			return;
		}

		if (!this.familiar$pending) {
			return;
		}
		if (mc.player == null || mc.gameMode == null) {
			this.familiar$clearPending();
			return;
		}

		boolean timedUse = this.familiar$pendingTimedUse;

		if (!mc.options.keyAttack.isDown()) {
			// 短按：主手做一次場景交互（雙模式物品不進蓄力）；沒有任何交互就補原版攻擊。
			this.familiar$clearPending();
			boolean acted = familiar$tryUseMainHand(mc, !timedUse);
			if (acted && mc.player.isUsingItem()) {
				this.familiar$charging = true;
			} else if (!acted) {
				familiar$attack(mc, ci);
			}
			return;
		}

		if (!down || (!timedUse && !familiar$targetsBlock(mc))) {
			// 開 GUI、滑鼠失去抓取、準星離開方塊：取消這次點擊，不補使用動作。
			this.familiar$clearPending();
			return;
		}

		if (System.currentTimeMillis() - this.familiar$pendingSince >= HOLD_THRESHOLD_MS) {
			this.familiar$clearPending();
			if (timedUse) {
				// 雙模式長按：現在才開始蓄力，威力由物品自身門檻決定。
				boolean acted = familiar$tryUseMainHand(mc, true);
				if (mc.player.isUsingItem()) {
					this.familiar$charging = true;
				} else if (!acted && familiar$targetsBlock(mc)) {
					familiar$attack(mc, ci);
				}
				// 已交互（開箱等）時不可再讓原版同 tick 接著挖掘。
				ci.cancel();
			} else {
				// 一般方塊長按：bypass 讓手動呼叫的 startAttack 不被自己攔下，正式開始挖掘。
				familiar$attack(mc, ci);
			}
			return;
		}

		// 還在門檻內：擋掉原版挖掘進度。
		ci.cancel();
	}
}
