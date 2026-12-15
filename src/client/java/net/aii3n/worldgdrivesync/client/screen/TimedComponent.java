package net.aii3n.worldgdrivesync.client.screen;

import net.aii3n.worldgdrivesync.session.DurationFormat;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.function.Function;
import java.util.function.Supplier;

final class TimedComponent {
	private final Instant since;
	private final Function<Instant, Component> factory;
	private long lastBucket = Long.MIN_VALUE;
	private @Nullable Component cached;

	TimedComponent(Instant since, Function<Instant, Component> factory) {
		this.since = since;
		this.factory = factory;
	}

	static Supplier<Component> fixed(Component value) {
		return () -> value;
	}

	Component get() {
		Instant now = Instant.now();
		long bucket = DurationFormat.displayBucket(since, now);
		if (cached == null || bucket != lastBucket) {
			lastBucket = bucket;
			cached = factory.apply(now);
		}
		return cached;
	}
}
