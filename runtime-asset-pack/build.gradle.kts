plugins {
    alias(libs.plugins.android.asset.pack)
}

assetPack {
    packName.set("runtime_asset_pack")
    dynamicDelivery {
        deliveryType.set("install-time")
    }
}
