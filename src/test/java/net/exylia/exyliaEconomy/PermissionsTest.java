package net.exylia.exyliaEconomy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Proxy;
import java.util.Set;
import org.bukkit.permissions.Permissible;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every node the plugin checks is declared, or the server defaults it to op and locks players out. */
class PermissionsTest {

    @Test
    @DisplayName("every permission node is declared in plugin.yml")
    void declared() throws Exception {
        String yaml = Files.readString(Path.of("src/main/resources/plugin.yml"));
        for (Field field : Permissions.class.getFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) continue;
            String node = (String) field.get(null);
            if (node.endsWith(".")) continue;
            assertTrue(yaml.contains("\n  " + node + ":\n"), node + " is missing from plugin.yml");
        }
    }

    @Test
    @DisplayName("give, take and set are granted per currency, for every currency, or by the admin node")
    void perCurrency() {
        Permissible tokens = holding("exyliaeconomy.admin.give.tokens");
        assertTrue(Permissions.canChange(tokens, "give", "tokens"));
        assertFalse(Permissions.canChange(tokens, "give", "money"));
        assertFalse(Permissions.canChange(tokens, "take", "tokens"));
        assertTrue(Permissions.canChange(holding("exyliaeconomy.admin.set"), "set", "credits"));
        assertTrue(Permissions.canChange(holding(Permissions.ADMIN), "take", "money"));
        assertFalse(Permissions.canChange(holding(), "give", "money"));
    }

    private static Permissible holding(String... nodes) {
        Set<String> held = Set.of(nodes);
        return (Permissible) Proxy.newProxyInstance(Permissible.class.getClassLoader(), new Class<?>[]{Permissible.class},
                (proxy, method, args) -> method.getName().equals("hasPermission") && args[0] instanceof String node
                        ? held.contains(node) : null);
    }
}
