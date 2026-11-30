package com.myiot.sim.engine;

import com.myiot.contracts.payload.Quality;

/** 한 시점의 태그 값. sourceTsMs에는 clockSkew 장애의 오차가 이미 들어 있다. */
public record TagSnapshot(Object value, Quality quality, long sourceTsMs) {}
