package com.squaretoast.kds;

import com.squaretoast.domain.kitchen.KitchenLoad;
import com.squaretoast.kds.KitchenLoadService.LoadView;
import com.squaretoast.realtime.RealtimePublisher;
import com.squaretoast.realtime.Topics;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * K9: puts each busy kitchen's load on the {@code kitchen} topic, at most every 5 s and only when it changed (items,
 * orders, quote or accept-now; {@code delayUntil} moves with the clock and alone is not a change). A kitchen that goes
 * idle gets one last update, then is forgotten. Several app instances may each publish the same value: harmless.
 */
@Component
class KitchenLoadPublisher {

    private record Key(int items, int orders, int quote, boolean accept) {
        static Key of(KitchenLoad l) {
            return new Key(l.openItems(), l.openOrders(), l.quoteMinutes(), l.acceptNow());
        }

        boolean idle() {
            return items == 0 && orders == 0 && accept;
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(KitchenLoadPublisher.class);

    private final KitchenLoadService loads;
    private final RealtimePublisher realtime;
    private final TransactionTemplate tx;
    private final boolean scheduled;
    private final Map<UUID, Key> last = new HashMap<>();

    KitchenLoadPublisher(KitchenLoadService loads, RealtimePublisher realtime, PlatformTransactionManager txm,
                         @Value("${squaretoast.kitchen.load.publish:true}") boolean scheduled) {
        this.loads = loads;
        this.realtime = realtime;
        this.tx = new TransactionTemplate(txm);
        this.scheduled = scheduled;
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    void tick() {
        if (!scheduled) {
            return;
        }
        try {
            publishChanged();
        } catch (DataAccessException e) {
            LOG.debug("kitchen load skipped: {}", e.getMessage()); // database away: next tick
        }
    }

    /** Publishes every location whose load changed since the last publish; returns how many it published. */
    synchronized int publishChanged() {
        Set<UUID> locations = new LinkedHashSet<>(loads.busyLocations());
        locations.addAll(last.keySet()); // so a kitchen that just went idle is told so
        int published = 0;
        for (UUID location : locations) {
            try {
                if (publishIfChanged(location)) {
                    published++;
                }
            } catch (RuntimeException e) {
                LOG.warn("kitchen load publish failed for location {}", location, e);
            }
        }
        return published;
    }

    private boolean publishIfChanged(UUID location) {
        KitchenLoad now = loads.load(location);
        Key key = Key.of(now);
        @Nullable Key before = last.get(location);
        if (key.equals(before) || (before == null && key.idle())) {
            return false;
        }
        tx.executeWithoutResult(s -> realtime.publish(location, Topics.KITCHEN, () -> LoadView.of(now)));
        if (key.idle()) {
            last.remove(location);
        } else {
            last.put(location, key);
        }
        return true;
    }
}
