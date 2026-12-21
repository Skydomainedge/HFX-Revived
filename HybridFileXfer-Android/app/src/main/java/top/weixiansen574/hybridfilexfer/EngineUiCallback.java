package top.weixiansen574.hybridfilexfer;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

import top.weixiansen574.hybridfilexfer.aidl.IHfxEngineCallback;

/** Binder may retain this stub; its page handler is detached on destruction or binding loss. */
final class EngineUiCallback extends IHfxEngineCallback.Stub {
    private final Consumer<String[]> delivery;

    EngineUiCallback(ActivityTaskOwner owner, long epoch, BiConsumer<String, String> handler) {
        delivery = owner.subscribe(epoch, event -> handler.accept(event[0], event[1]));
    }

    @Override public void onEvent(String eventName, String payloadJson) {
        delivery.accept(new String[]{eventName, payloadJson});
    }
}
