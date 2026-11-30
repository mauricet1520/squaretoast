package com.squaretoast.kds;

import com.squaretoast.device.DevicePrincipal;
import com.squaretoast.kds.KitchenLoadService.LoadView;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/**
 * K9: the caller's kitchen load and quote. Internal (device token): staff screens and the guest-online session's
 * server side read it; guests never see it directly.
 */
@RestController
class KitchenLoadController {

    private final KitchenLoadService loads;

    KitchenLoadController(KitchenLoadService loads) {
        this.loads = loads;
    }

    @GetMapping(path = "/kitchen/load", version = "1")
    LoadView load(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device) {
        return LoadView.of(loads.load(device.locationId()));
    }
}
