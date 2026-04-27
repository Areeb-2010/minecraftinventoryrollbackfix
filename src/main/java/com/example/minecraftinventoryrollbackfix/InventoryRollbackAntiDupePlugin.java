package com.example.minecraftinventoryrollbackfix;

import com.example.minecraftinventoryrollbackfix.listener.DeathRestoreListener;
import org.bukkit.plugin.java.JavaPlugin;

public class InventoryRollbackAntiDupePlugin extends JavaPlugin {

    @Override
    public void onEnable() {
        saveDefaultConfig();

        if (!getConfig().getBoolean("anti_dupe.enabled", true)) {
            getLogger().info("Anti-dupe listener is disabled by config.");
            return;
        }

        getServer().getPluginManager().registerEvents(new DeathRestoreListener(this), this);
        getLogger().info("Anti-dupe listener enabled.");
    }
}
