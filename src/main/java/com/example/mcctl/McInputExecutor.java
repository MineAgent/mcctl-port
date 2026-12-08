// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 MineAgent

package com.example.mcctl;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.Window;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Turns mcctl actions into real Minecraft input.
 *
 * <p>Everything is executed on the client (render) thread through {@link Minecraft#execute}. Two
 * mechanisms are used, exactly like the vanilla input pipeline:</p>
 *
 * <ul>
 *   <li>In game (no screen open): a key/mouse code is turned into an
 *       {@link InputConstants.Key} and fed to {@link KeyMapping}. {@code click()} feeds
 *       {@code consumeClick()}-driven actions (hotbar, inventory, drop, attack, use, ...) and
 *       {@code set(..., true/false)} feeds {@code isDown()}-driven actions (walking, sneaking,
 *       sprinting, breaking blocks, ...).</li>
 *   <li>With a screen open: events are forwarded to that {@link Screen} (so {@code E} closes the
 *       inventory, {@code esc} goes back one screen, mouse clicks hit buttons/slots).</li>
 * </ul>
 *
 * <p>Minecraft 1.21.1 uses GLFW for input and window handling. The cursor is the game's own
 * {@link MouseHandler#xpos()}/{@link MouseHandler#ypos()}: {@code mouse goto} warps the real pointer
 * with {@link GLFW#glfwSetCursorPos}, so no separate logical cursor is kept. That also means native
 * Wayland displays cannot be warped (GLFW does not support it there); the position is still synced
 * into {@code MouseHandler} so a click in the same request lands on the target.</p>
 */
public final class McInputExecutor implements InputExecutor {
	private static final Logger LOG = LogManager.getLogger("mcctl");

	/** How long the HTTP thread waits for the typing commands to finish on the client thread. */
	private static final long TYPE_TIMEOUT_MS = 5_000L;

	/** Reported by {@code type} / {@code typeEnter} when there is nothing to type into. */
	private static final String NO_TEXT_BOX =
			"no focused text box - open the chat box with T first (anvil, sign and book are not supported)";

	/** private MouseHandler#onScroll(long, double, double) - used for the mouse wheel. */
	private static Method onScroll;

	/** private MouseHandler#xpos / #ypos - synced after an absolute cursor move. */
	private static Field cursorX;
	private static Field cursorY;

	private static Minecraft mc() {
		return Minecraft.getInstance();
	}

	private static void onClientThread(Runnable task) {
		Minecraft minecraft = mc();
		if (minecraft == null) {
			return;
		}
		try {
			if (minecraft.isSameThread()) {
				task.run();
			} else {
				minecraft.execute(task);
			}
		} catch (RuntimeException e) {
			LOG.debug("input dropped (game shutting down?)", e);
		}
	}

	/** Window pixels to the GUI-scaled space {@link Screen} works in (same maths as MouseHandler). */
	private static double scaledX(Window window, double x) {
		return x * window.getGuiScaledWidth() / window.getScreenWidth();
	}

	private static double scaledY(Window window, double y) {
		return y * window.getGuiScaledHeight() / window.getScreenHeight();
	}

	/** Tells the open screen that the cursor moved, so hover state follows a warp immediately. */
	private static void dispatchMouseMoved(Minecraft minecraft, Window window, double x, double y) {
		Screen screen = minecraft.screen;
		if (screen != null) {
			screen.mouseMoved(scaledX(window, x), scaledY(window, y));
		}
	}

	/**
	 * Runs a task on the client thread and hands its result back to the caller.
	 *
	 * <p>Only used by the typing commands, which have to report a failure (no text box) as an HTTP
	 * status; everything else stays fire-and-forget.</p>
	 */
	private static String callOnClientThread(Supplier<String> task, long timeoutMs) {
		Minecraft minecraft = mc();
		if (minecraft == null) {
			return "Minecraft client is not running";
		}
		if (minecraft.isSameThread()) {
			return task.get();
		}

		CompletableFuture<String> result = new CompletableFuture<>();
		minecraft.execute(() -> {
			try {
				result.complete(task.get());
			} catch (Throwable t) {
				result.completeExceptionally(t);
			}
		});

		try {
			return result.get(timeoutMs, TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			return "the client thread did not answer within " + timeoutMs + " ms";
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return "interrupted";
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			return cause == null ? String.valueOf(e) : String.valueOf(cause);
		}
	}

	/**
	 * @return true when the chat box is open <em>right now</em>. The screen is read fresh on every
	 *         call, nothing about the chat box is remembered between requests.
	 */
	private static boolean chatFocused(Minecraft minecraft) {
		return minecraft.screen instanceof ChatScreen;
	}

	/** @return the focused text box of that screen, or {@code null} (chat box yes, anvil/sign/book no) */
	private static EditBox focusedTextBox(Screen screen) {
		return screen != null && screen.getFocused() instanceof EditBox box ? box : null;
	}

	// ------------------------------------------------------------ global keys

	/**
	 * Keys Minecraft 1.21.1's {@code KeyboardHandler} handles before screens and key bindings.
	 *
	 * <p>Fullscreen and screenshot honour the user's key bindings and also apply while a screen is
	 * open, like vanilla. Hide-GUI (F1) and the debug overlay (F3) only apply in the world.</p>
	 *
	 * @return true when the key was consumed by the global handling
	 */
	private static boolean handleGlobalKey(Minecraft minecraft, int code) {
		if (minecraft.options.keyFullscreen.matches(code, 0)) {
			minecraft.getWindow().toggleFullScreen();
			minecraft.options.fullscreen().set(minecraft.getWindow().isFullscreen());
			return true;
		}
		if (minecraft.options.keyScreenshot.matches(code, 0)) {
			Screenshot.grab(minecraft.gameDirectory, minecraft.getMainRenderTarget(),
					minecraft.gui.getChat()::addMessage);
			return true;
		}
		if (minecraft.screen != null) {
			return false;
		}
		if (code == GLFW.GLFW_KEY_F1) {
			minecraft.options.hideGui = !minecraft.options.hideGui;
			return true;
		}
		if (code == Keys.F3) {
			// F3 alone toggles the debug overlay; that logic lives in KeyboardHandler.
			minecraft.getDebugOverlay().toggleOverlay();
			return true;
		}
		return false;
	}

	/** @return true for keys handled by {@link #handleGlobalKey} (their release is swallowed too) */
	private static boolean isGlobalKey(Minecraft minecraft, int code) {
		return code == GLFW.GLFW_KEY_F1
				|| code == Keys.F3
				|| minecraft.options.keyFullscreen.matches(code, 0)
				|| minecraft.options.keyScreenshot.matches(code, 0);
	}

	// ------------------------------------------------------------------ keys

	@Override
	public void keyDown(String canonicalKey) {
		int code = Keys.code(canonicalKey);
		onClientThread(() -> {
			Minecraft minecraft = mc();
			if (isGlobalKey(minecraft, code)) {
				handleGlobalKey(minecraft, code);
				return;
			}

			Screen screen = minecraft.screen;

			// While the chat box is open the routing follows intent, and the chat box state is read
			// fresh for every request (nothing is cached):
			//   * E / Q / 1-9  -> close the chat box, then run as usual. Vanilla skips
			//     handleKeybinds() while a screen is open, so the open/close/drop/select actions
			//     would otherwise be swallowed.
			//   * editing keys (backspace, arrows, enter, ...) and esc -> stay in the chat box.
			//   * everything else (WASD, space, ...) -> keep controlling the game while typing.
			if (screen != null && chatFocused(minecraft)) {
				if (Keys.isChatAction(code)) {
					screen.keyPressed(Keys.ESC, 0, 0);
					screen = minecraft.screen;
				} else if (Keys.isTextEditing(code) || code == Keys.ESC) {
					screen.keyPressed(code, 0, 0);
					return;
				} else {
					screen = null;
				}
			}

			if (screen != null) {
				screen.keyPressed(code, 0, 0);
				return;
			}
			if (code == Keys.ESC) {
				minecraft.pauseGame(false);
				return;
			}

			InputConstants.Key key = InputConstants.Type.KEYSYM.getOrCreate(code);
			KeyMapping.click(key);
			KeyMapping.set(key, true);
		});
	}

	@Override
	public void keyUp(String canonicalKey) {
		int code = Keys.code(canonicalKey);
		onClientThread(() -> {
			Minecraft minecraft = mc();
			if (isGlobalKey(minecraft, code)) {
				// The press was handled globally, so the release must not be forwarded.
				return;
			}

			KeyMapping.set(InputConstants.Type.KEYSYM.getOrCreate(code), false);

			Screen screen = minecraft.screen;
			if (screen == null) {
				return;
			}
			if (chatFocused(minecraft) && !Keys.isTextEditing(code) && code != Keys.ESC) {
				// The press went to the game (movement keys and friends), so the release must too.
				return;
			}
			screen.keyReleased(code, 0, 0);
		});
	}

	// ----------------------------------------------------------------- typing

	@Override
	public String typeText(String text) {
		return callOnClientThread(() -> {
			Minecraft minecraft = mc();
			if (minecraft == null) {
				return "Minecraft client is not running";
			}
			if (text == null || text.isEmpty()) {
				return "nothing to type";
			}

			Screen screen = minecraft.screen;
			if (focusedTextBox(screen) == null) {
				return NO_TEXT_BOX;
			}

			// 1.21.1's charTyped(char, int) only has a UTF-16 unit to work with, exactly like the
			// vanilla GLFW char callback; code points outside the BMP are truncated the same way.
			for (int i = 0; i < text.length(); ) {
				int codepoint = text.codePointAt(i);
				i += Character.charCount(codepoint);
				screen.charTyped((char) codepoint, 0);
			}
			return null;
		}, TYPE_TIMEOUT_MS);
	}

	@Override
	public String typeEnter() {
		return callOnClientThread(() -> {
			Minecraft minecraft = mc();
			if (minecraft == null) {
				return "Minecraft client is not running";
			}

			Screen screen = minecraft.screen;
			if (focusedTextBox(screen) == null) {
				return NO_TEXT_BOX;
			}

			screen.keyPressed(Keys.ENTER, 0, 0);
			return null;
		}, TYPE_TIMEOUT_MS);
	}

	// ----------------------------------------------------------- mouse buttons

	@Override
	public void mouseButtonDown(String canonicalButton) {
		int button = Keys.mouseButton(canonicalButton);
		onClientThread(() -> {
			Minecraft minecraft = mc();
			Screen screen = minecraft.screen;
			if (screen != null && !chatFocused(minecraft)) {
				Window window = minecraft.getWindow();
				MouseHandler mouse = minecraft.mouseHandler;
				if (window != null && mouse != null) {
					screen.mouseClicked(scaledX(window, mouse.xpos()), scaledY(window, mouse.ypos()), button);
				}
				return;
			}
			InputConstants.Key key = InputConstants.Type.MOUSE.getOrCreate(button);
			// The window usually does not have focus while the game is driven from a terminal, so
			// the game may not consider the mouse grabbed. Mark the hold so MinecraftMixin can keep
			// Minecraft#continueAttack running (survival block breaking needs it).
			if (button == 0) {
				SyntheticInput.setAttackHeld(true);
			}
			KeyMapping.click(key);
			KeyMapping.set(key, true);
		});
	}

	@Override
	public void mouseButtonUp(String canonicalButton) {
		int button = Keys.mouseButton(canonicalButton);
		onClientThread(() -> {
			Minecraft minecraft = mc();
			InputConstants.Key key = InputConstants.Type.MOUSE.getOrCreate(button);
			if (button == 0) {
				// Cleared even when the release is forwarded to a screen: the hold is over either way.
				SyntheticInput.setAttackHeld(false);
			}
			KeyMapping.set(key, false);

			Screen screen = minecraft.screen;
			if (screen != null && !chatFocused(minecraft)) {
				Window window = minecraft.getWindow();
				MouseHandler mouse = minecraft.mouseHandler;
				if (window != null && mouse != null) {
					screen.mouseReleased(scaledX(window, mouse.xpos()), scaledY(window, mouse.ypos()), button);
				}
			}
		});
	}

	// ------------------------------------------------------------ mouse motion

	@Override
	public void mouseMove(int dx, int dy) {
		onClientThread(() -> {
			Minecraft minecraft = mc();
			Screen screen = minecraft.screen;

			if (screen != null && !chatFocused(minecraft) && minecraft.getWindow() != null
					&& minecraft.mouseHandler != null && !minecraft.mouseHandler.isMouseGrabbed()) {
				// GUI: move the real cursor and keep the tracked position in step. GLFW only feeds
				// the new position back through the cursor callback on the next glfwPollEvents - and
				// under Xwayland a warp often produces no callback at all - so without the sync the
				// deltas would not accumulate and a following click would use the old spot.
				Window window = minecraft.getWindow();
				MouseHandler mouse = minecraft.mouseHandler;
				int px = clamp((int) Math.round(mouse.xpos()) + dx, 0, Math.max(window.getScreenWidth() - 1, 0));
				int py = clamp((int) Math.round(mouse.ypos()) + dy, 0, Math.max(window.getScreenHeight() - 1, 0));
				GLFW.glfwSetCursorPos(window.getWindow(), px, py);
				syncCursorPos(mouse, px, py);
				dispatchMouseMoved(minecraft, window, px, py);
				return;
			}

			LocalPlayer player = minecraft.player;
			if (player == null) {
				return;
			}
			// Same maths as MouseHandler#turnPlayer: sensitivity curve, invert options,
			// then Entity#turn applies the final *0.15.
			double sensitivity = minecraft.options.sensitivity().get();
			double factor = sensitivity * 0.6 + 0.2;
			factor = factor * factor * factor * 8.0;
			double yaw = dx * factor;
			double pitch = dy * factor;
			// 1.21.1 has no horizontal invert option; only Y can be inverted.
			if (minecraft.options.invertYMouse().get()) {
				pitch = -pitch;
			}
			player.turn(yaw, pitch);
		});
	}

	// ----------------------------------------------------------- cursor position

	/**
	 * Puts the cursor at an absolute window-pixel position (the space {@code GET /mouse} reports and
	 * the screenshots use).
	 *
	 * <p>Doing nothing while no screen is open is deliberate: in the world the window backend
	 * disables the cursor and parks it at the window centre, so there is no free cursor to move
	 * (turn the view with {@code mouse move} instead). This is decided by the open screen, not by
	 * the game's grabbed state, because that state also goes false when the window loses focus -
	 * the world would otherwise behave differently depending on focus.</p>
	 */
	@Override
	public void mouseGoto(int x, int y) {
		onClientThread(() -> {
			Minecraft minecraft = mc();
			if (minecraft == null || minecraft.mouseHandler == null || minecraft.getWindow() == null) {
				return;
			}
			MouseHandler mouse = minecraft.mouseHandler;
			if (minecraft.screen == null) {
				LOG.debug("mouse goto ignored: no screen open, the world has no free cursor");
				return;
			}

			Window window = minecraft.getWindow();
			int px = clamp(x, 0, Math.max(window.getScreenWidth() - 1, 0));
			int py = clamp(y, 0, Math.max(window.getScreenHeight() - 1, 0));
			GLFW.glfwSetCursorPos(window.getWindow(), px, py);
			// GLFW only reports the new position back through the cursor callback, which runs on the
			// next glfwPollEvents, so a click in the same request would still use the old spot.
			// Mirror MouseHandler#releaseMouse (it patches xpos/ypos right after glfwSetCursorPos).
			syncCursorPos(mouse, px, py);
			dispatchMouseMoved(minecraft, window, px, py);
		});
	}

	/**
	 * @return the cursor state as {@code "<field>：<value>"} lines, read on the client thread
	 * @throws IllegalStateException when the client is gone or does not answer in time
	 */
	@Override
	public String mousePosition() {
		if (mc() == null) {
			throw new IllegalStateException("Minecraft client is not running");
		}

		CompletableFuture<String> result = new CompletableFuture<>();
		onClientThread(() -> {
			try {
				result.complete(describeMouse());
			} catch (Throwable t) {
				result.completeExceptionally(t);
			}
		});

		try {
			return result.get(TYPE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			throw new IllegalStateException("the client thread did not answer within " + TYPE_TIMEOUT_MS + " ms");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("interrupted");
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			if (cause instanceof RuntimeException runtime) {
				throw runtime;
			}
			throw new IllegalStateException(cause == null ? String.valueOf(e) : String.valueOf(cause), cause);
		}
	}

	/** Runs on the client thread: reads the cursor in window pixels and in GUI-scaled units. */
	private static String describeMouse() {
		Minecraft minecraft = mc();
		Window window = minecraft == null ? null : minecraft.getWindow();
		MouseHandler mouse = minecraft == null ? null : minecraft.mouseHandler;
		if (window == null || mouse == null) {
			throw new IllegalStateException("the client is still starting up");
		}

		Screen screen = minecraft.screen;

		// Exactly the five lines the Fabric 2.0.0 build reports (光标/缩放/窗口/GUI/界面), read fresh
		// on every request. There is deliberately no "grabbed" line: the feature set is defined in
		// terms of what mcctl can do, and a mouse-grab flag would invite blaming input failures on it.
		//
		// The position is the game's own MouseHandler#xpos/ypos. GLFW stops delivering motion while
		// the pointer is outside the window, so the value can be stale there; that is a backend
		// limitation of 1.21.1, not an extra field (mouse goto re-seats the position when needed).
		return new StringBuilder()
				.append("光标：").append(decimal(mouse.xpos())).append(' ').append(decimal(mouse.ypos())).append('\n')
				.append("缩放：").append(decimal(scaledX(window, mouse.xpos()))).append(' ')
				.append(decimal(scaledY(window, mouse.ypos()))).append('\n')
				.append("窗口：").append(window.getScreenWidth()).append('x').append(window.getScreenHeight()).append('\n')
				.append("GUI：").append(window.getGuiScaledWidth()).append('x')
				.append(window.getGuiScaledHeight()).append('\n')
				.append("界面：").append(screen == null ? "无" : screen.getClass().getSimpleName()).append('\n')
				.toString();
	}

	private static String decimal(double value) {
		return String.format(Locale.ROOT, "%.1f", value);
	}

	private static int clamp(int value, int min, int max) {
		return value < min ? min : Math.min(value, max);
	}

	private static void syncCursorPos(MouseHandler mouse, double x, double y) {
		try {
			if (cursorX == null) {
				cursorX = MouseHandler.class.getDeclaredField("xpos");
				cursorX.setAccessible(true);
				cursorY = MouseHandler.class.getDeclaredField("ypos");
				cursorY.setAccessible(true);
			}
			cursorX.setDouble(mouse, x);
			cursorY.setDouble(mouse, y);
		} catch (ReflectiveOperationException | RuntimeException e) {
			// Not fatal: the real cursor still moved, only a click in the same request might use the
			// previous position (put a small delay in front of the click then).
			LOG.debug("could not sync the tracked cursor position", e);
		}
	}

	@Override
	public void mouseScroll(double amount) {
		onClientThread(() -> {
			Minecraft minecraft = mc();
			Screen screen = minecraft.screen;
			if (screen != null && !chatFocused(minecraft)) {
				Window window = minecraft.getWindow();
				MouseHandler mouse = minecraft.mouseHandler;
				if (window != null && mouse != null) {
					screen.mouseScrolled(scaledX(window, mouse.xpos()), scaledY(window, mouse.ypos()), 0.0, amount);
				}
				return;
			}
			try {
				if (onScroll == null) {
					onScroll = minecraft.mouseHandler.getClass().getDeclaredMethod("onScroll",
							long.class, double.class, double.class);
					onScroll.setAccessible(true);
				}
				onScroll.invoke(minecraft.mouseHandler, minecraft.getWindow().getWindow(), 0.0, amount);
			} catch (ReflectiveOperationException | RuntimeException e) {
				LOG.debug("mouse wheel is unavailable in this Minecraft build", e);
			}
		});
	}

	// ------------------------------------------------------------------- chat

	/** Sends plain chat, or a {@code /} command. */
	@Override
	public void sendChat(String message) {
		onClientThread(() -> {
			Minecraft minecraft = mc();
			ClientPacketListener connection = minecraft.getConnection();
			if (connection == null) {
				LOG.warn("cannot send chat message, not in a world: " + message);
				return;
			}
			if (message.startsWith("/")) {
				connection.sendCommand(message.substring(1));
			} else {
				connection.sendChat(message);
			}
		});
	}

	// ------------------------------------------------------------- screenshot

	@Override
	public byte[] captureScreenshot() throws Exception {
		Minecraft minecraft = mc();
		if (minecraft == null) {
			throw new IllegalStateException("Minecraft client is not running");
		}

		CompletableFuture<byte[]> result = new CompletableFuture<>();
		onClientThread(() -> {
			try {
				// Same readback vanilla uses for F2. In 1.21.1 takeScreenshot returns the image
				// directly, so the PNG can be encoded in memory - no temporary file needed.
				RenderTarget target = minecraft.getMainRenderTarget();
				NativeImage image = Screenshot.takeScreenshot(target);
				try {
					result.complete(image.asByteArray());
				} finally {
					image.close();
				}
			} catch (Throwable t) {
				result.completeExceptionally(t);
			}
		});

		try {
			return result.get(15, TimeUnit.SECONDS);
		} catch (TimeoutException e) {
			throw new IOException("screenshot timed out (is the game window rendering?)", e);
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			throw cause instanceof Exception exception ? exception : new IOException(cause);
		}
	}

	// ------------------------------------------------------------------ state

	@Override
	public void releaseAll() {
		onClientThread(() -> {
			SyntheticInput.setAttackHeld(false);
			KeyMapping.releaseAll();
			Minecraft minecraft = mc();
			if (minecraft != null && minecraft.options != null) {
				minecraft.options.keyAttack.setDown(false);
				minecraft.options.keyUse.setDown(false);
				minecraft.options.keyPickItem.setDown(false);
			}
		});
	}

	@Override
	public boolean isReady() {
		// The game is running: menus can be driven as well, so input is deliverable even
		// before a world is loaded.
		return mc() != null;
	}

	@Override
	public boolean inWorld() {
		Minecraft minecraft = mc();
		return minecraft != null && minecraft.player != null && minecraft.level != null;
	}

	@Override
	public String unavailableReason() {
		return mc() == null ? "Minecraft client is not running" : "unknown";
	}
}
