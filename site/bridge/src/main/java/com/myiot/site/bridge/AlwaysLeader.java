package com.myiot.site.bridge;

import org.springframework.stereotype.Component;

@Component
public class AlwaysLeader implements LeaderElector {
    @Override
    public boolean isLeader() {
        return true;
    }
}
