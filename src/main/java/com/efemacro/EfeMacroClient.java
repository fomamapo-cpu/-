package com.efemacro;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.ToggleKeyMapping;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Одна клавиша (Настройки -> Управление -> "EFE Macro") делает E -> F -> E
 * за один клиентский тик, без задержек:
 *
 *   E - открыть инвентарь (курсор игра сама ставит в центр экрана)
 *   F - как в ванили: слот под курсором меняется со второй рукой
 *   E - закрыть инвентарь
 *
 * После макроса зажатые клавиши (W, Ctrl, ЛКМ и т.д.) возвращаются,
 * так что бег и атака не сбрасываются.
 */
public class EfeMacroClient implements ClientModInitializer {

    private static final Logger LOGGER = LoggerFactory.getLogger("efemacro");

    /** Кнопка 40 в SWAP-клике = вторая рука (то же самое, что делает F в инвентаре). */
    private static final int OFFHAND_BUTTON = 40;

    /** Размер окна инвентаря игрока (запасной вариант, если не удалось прочитать поля). */
    private static final int INVENTORY_WIDTH = 176;
    private static final int INVENTORY_HEIGHT = 166;

    private static KeyMapping triggerKey;

    // Метод клика по слоту ищем по имени при первом запуске: в 26.x Mojang его переименовывали
    // (handleInventoryMouseClick / handleContainerInput, ClickType / ContainerInput).
    private static boolean clickResolved;
    private static Method clickMethod;
    private static Object swapConstant;

    @Override
    public void onInitializeClient() {
        KeyMapping.Category category =
                KeyMapping.Category.register(Identifier.fromNamespaceAndPath("efemacro", "main"));

        // -1 = клавиша не назначена, выбираешь сам в настройках
        triggerKey = KeyMappingHelper.registerKeyMapping(
                new KeyMapping("key.efemacro.trigger", -1, category));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            // Выгребаем все нажатия за тик, но макрос запускаем один раз
            boolean pressed = false;
            while (triggerKey.consumeClick()) {
                pressed = true;
            }
            if (pressed) {
                runEfe(client);
            }
        });
    }

    private static void runEfe(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.gameMode == null) return;
        if (mc.screen != null) return; // уже открыт какой-то экран - не лезем
        if (player.isSpectator() || !player.isAlive()) return;

        // Запоминаем, какие клавиши были зажаты (открытие экрана их сбрасывает)
        KeyMapping[] keys = mc.options.keyMappings;
        boolean[] wasDown = new boolean[keys.length];
        for (int i = 0; i < keys.length; i++) {
            wasDown[i] = keys[i].isDown();
        }

        // E: открыть инвентарь
        InventoryScreen screen = new InventoryScreen(player);
        mc.setScreen(screen);

        // F: слот под курсором <-> вторая рука
        int slotId = findSlotUnderCursor(mc, screen);
        if (slotId >= 0) {
            swapWithOffhand(mc, screen.getMenu().containerId, slotId, player);
        }

        // E: закрыть инвентарь (как в ванили: шлёт серверу пакет закрытия окна)
        screen.onClose();

        // Возвращаем зажатые клавиши, чтобы бег/ходьба/приседание/атака не прерывались.
        // Залипающие (toggle) клавиши не трогаем - они свой режим не теряют.
        for (int i = 0; i < keys.length; i++) {
            if (wasDown[i] && keys[i] != triggerKey && !(keys[i] instanceof ToggleKeyMapping)) {
                keys[i].setDown(true);
            }
        }
    }

    /**
     * Индекс слота под курсором или -1.
     * При открытии экрана игра ставит курсор ровно в центр окна - берём эту точку
     * и проверяем слоты так же, как это делает сам инвентарь (слот +-1 пиксель).
     */
    private static int findSlotUnderCursor(Minecraft mc, AbstractContainerScreen<?> screen) {
        int guiWidth = mc.getWindow().getGuiScaledWidth();
        int guiHeight = mc.getWindow().getGuiScaledHeight();

        double mouseX = guiWidth / 2.0;
        double mouseY = guiHeight / 2.0;

        // leftPos/topPos защищённые, читаем через рефлексию (в 26.x имена не обфусцированы).
        int leftPos = readIntField(screen, "leftPos", (guiWidth - INVENTORY_WIDTH) / 2);
        int topPos = readIntField(screen, "topPos", (guiHeight - INVENTORY_HEIGHT) / 2);

        double relX = mouseX - leftPos;
        double relY = mouseY - topPos;

        AbstractContainerMenu menu = screen.getMenu();
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (!slot.isActive()) continue;
            if (relX >= slot.x - 1 && relX < slot.x + 17
                    && relY >= slot.y - 1 && relY < slot.y + 17) {
                return i;
            }
        }
        return -1;
    }

    private static int readIntField(Object target, String name, int fallback) {
        try {
            Field field = AbstractContainerScreen.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.getInt(target);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return fallback;
        }
    }

    private static void swapWithOffhand(Minecraft mc, int containerId, int slotId, LocalPlayer player) {
        if (!clickResolved) {
            resolveClickMethod(mc);
        }
        if (clickMethod == null) return;
        try {
            clickMethod.invoke(mc.gameMode, containerId, slotId, OFFHAND_BUTTON, swapConstant, player);
        } catch (ReflectiveOperationException | RuntimeException e) {
            LOGGER.error("EFE Macro: не удалось выполнить свап слота", e);
        }
    }

    private static void resolveClickMethod(Minecraft mc) {
        clickResolved = true;
        for (Method method : mc.gameMode.getClass().getMethods()) {
            String name = method.getName();
            if (!name.equals("handleInventoryMouseClick") && !name.equals("handleContainerInput")) continue;
            if (method.getParameterCount() != 5) continue;

            Class<?> clickType = method.getParameterTypes()[3];
            if (!clickType.isEnum()) continue;

            for (Object constant : clickType.getEnumConstants()) {
                if (((Enum<?>) constant).name().equals("SWAP")) {
                    clickMethod = method;
                    swapConstant = constant;
                    return;
                }
            }
        }
        LOGGER.error("EFE Macro: не найден метод клика по слоту в MultiPlayerGameMode - свап работать не будет");
    }
}
