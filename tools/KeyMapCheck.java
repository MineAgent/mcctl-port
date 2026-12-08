// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 MineAgent

import com.example.mcctl.Keys;

import java.lang.reflect.Field;
import java.util.Map;

/**
 * Headless check for the key-name layer: every canonical name in {@code Keys} resolves to a GLFW
 * key code, every alias still resolves, and the semantic mouse buttons round-trip.
 *
 * <p>Minecraft 1.21.1 uses GLFW key codes, so {@code Keys} is a plain name -&gt; int table with no
 * Minecraft dependency. This test therefore needs no game jar at all.</p>
 *
 * <pre>
 * javac --release 21 -encoding UTF-8 -d /tmp/keycheck src/main/java/com/example/mcctl/Keys.java tools/KeyMapCheck.java
 * java -cp /tmp/keycheck KeyMapCheck
 * </pre>
 */
public final class KeyMapCheck {
	private KeyMapCheck() {
	}

	public static void main(String[] args) throws Exception {
		Class<?> keys = Class.forName("com.example.mcctl.Keys");
		Field canonField = keys.getDeclaredField("CANON");
		canonField.setAccessible(true);
		@SuppressWarnings("unchecked")
		Map<String, Integer> canon = (Map<String, Integer>) canonField.get(null);

		Class<?> aliasClass = Class.forName("com.example.mcctl.Keys");
		Field aliasField = aliasClass.getDeclaredField("ALIAS");
		aliasField.setAccessible(true);
		@SuppressWarnings("unchecked")
		Map<String, String> aliases = (Map<String, String>) aliasField.get(null);

		int failures = 0;
		for (Map.Entry<String, Integer> entry : canon.entrySet()) {
			String canonical = Keys.canonical(entry.getKey());
			if (!entry.getKey().equals(canonical)) {
				System.out.println("MISSING canonical " + entry.getKey());
				failures++;
				continue;
			}
			int code = Keys.code(canonical);
			if (code != entry.getValue() || code <= 0) {
				System.out.println("BAD code " + entry.getKey() + " -> " + code);
				failures++;
			}
		}
		for (Map.Entry<String, String> entry : aliases.entrySet()) {
			String canonical = Keys.canonical(entry.getKey());
			if (canonical == null || !canonical.equals(entry.getValue())) {
				System.out.println("BAD alias " + entry.getKey() + " -> " + canonical);
				failures++;
			}
		}
		for (int button = 0; button <= 2; button++) {
			String name = Keys.mouseButtonName(button);
			if (Keys.mouseButton(name) != button) {
				System.out.println("BAD mouse button " + button + " -> " + name);
				failures++;
			}
		}

		System.out.println("key names: " + canon.size() + ", aliases: " + aliases.size()
				+ ", mouse buttons: 3");
		System.out.println("samples: W=" + Keys.code("W")
				+ " ESC=" + Keys.code("ESC")
				+ " F3=" + Keys.code("F3")
				+ " ENTER=" + Keys.code("ENTER"));
		if (failures > 0) {
			System.out.println("KEY MAP CHECK FAILED");
			System.exit(1);
		}
		System.out.println("KEY MAP CHECK OK");
	}
}
