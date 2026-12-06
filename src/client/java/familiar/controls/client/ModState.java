package familiar.controls.client;

/** 由 /famctrl <boolean> 控制的全域開關；只存在於本次遊戲工作階段，重啟後重置為 true。 */
public final class ModState {
	public static boolean enabled = true;

	private ModState() {
	}
}
