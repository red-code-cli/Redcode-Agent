plugins {
    id("opencode.android.assetpack")
}

assetPack {
    packName.set("runtime_asset_pack")
    dynamicDelivery {
        deliveryType.set("install-time")
    }
}
