package com.myiot.site.bridge;

import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** bridge.ha.mode=single: 인스턴스 1개, 항상 액티브. start()에서 리스너에 true를 한 번 알린다. */
public class AlwaysLeader implements LeaderElector {
    private final List<Consumer<Boolean>> listeners = new CopyOnWriteArrayList<>();

    @Override
    public boolean isLeader() {
        return true;
    }

    @Override
    public void addListener(Consumer<Boolean> listener) {
        listeners.add(listener);
    }

    @Override
    public void start(Properties kafkaCommon) {
        listeners.forEach(l -> l.accept(true));
    }
}
