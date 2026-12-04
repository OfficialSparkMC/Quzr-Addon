
package com.macekill.addon;

import com.macekill.addon.commands.BlacklistCommand;
import com.macekill.addon.commands.ProtectCommand;
import com.macekill.addon.commands.TpCommand;

import com.macekill.addon.modules.AdvancedNoFall;
import com.macekill.addon.modules.AntiCreeper;
import com.macekill.addon.modules.AntiPop;
import com.macekill.addon.modules.ArrowKiller;
import com.macekill.addon.modules.AutoMsgModule;
import com.macekill.addon.modules.AutoRise;
import com.macekill.addon.modules.AutoTotemToHotbar;
import com.macekill.addon.modules.MaceBreakerPro;
import com.macekill.addon.modules.NearestPlayerHUD;
import com.macekill.addon.modules.Rise;
import com.macekill.addon.modules.SpeedModule;
import com.macekill.addon.modules.AutoShulkerBox;
import com.macekill.addon.modules.Blacklist;
import com.macekill.addon.modules.AutoTpaReject;
import com.macekill.addon.modules.SpearKill;
import com.macekill.addon.modules.UltraAura;
import com.macekill.addon.modules.EnderChestMace;
import com.macekill.addon.modules.RemoteEnderChest;
import com.macekill.addon.modules.AutoGGModule;
import com.macekill.addon.modules.AutoMineModule;
import com.macekill.addon.modules.CreativeGiveModule;
import com.macekill.addon.modules.CustomPotionModule;
import com.macekill.addon.modules.MaceKillModule;
import com.macekill.addon.modules.PlayerTp;
import com.macekill.addon.modules.AntiAirMiss;
import com.macekill.addon.modules.FreecamTp;
import com.macekill.addon.modules.Hitback;
import com.macekill.addon.modules.InfiniteReach;
import com.macekill.addon.modules.MassTpa;
import com.macekill.addon.modules.Smasher;

import meteordevelopment.meteorclient.addons.MeteorAddon;
import meteordevelopment.meteorclient.commands.Commands;
import meteordevelopment.meteorclient.systems.modules.Category;
import meteordevelopment.meteorclient.systems.modules.Modules;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MaceKillAddon extends MeteorAddon {

    public static final Logger LOG =
        LoggerFactory.getLogger("Qazr-Addons");

    public static final Category CATEGORY =
        new Category("Qazr-addon");

    @Override
    public void onInitialize() {
        LOG.info("Qazr Addons initializing...");

        meteordevelopment.meteorclient.MeteorClient.EVENT_BUS.subscribe(
            new com.macekill.addon.utils.PacketGuard()
        );

        // ---- Mace combat ----
        Modules.get().add(new MaceKillModule());
        Modules.get().add(new MaceBreakerPro());
        Modules.get().add(new EnderChestMace());
        Modules.get().add(new RemoteEnderChest());
        Modules.get().add(new Smasher());

        // ---- Combat ----
        Modules.get().add(new FreecamTp());
        Modules.get().add(new Hitback());
        Modules.get().add(new MassTpa());
        Modules.get().add(new UltraAura());
        Modules.get().add(new Blacklist());
        Modules.get().add(new ArrowKiller());
        Modules.get().add(new InfiniteReach());
        Modules.get().add(new SpearKill());
        Modules.get().add(new AntiAirMiss());

        // ---- Movement ----
        Modules.get().add(new AutoRise());
        Modules.get().add(new Rise());
        Modules.get().add(new SpeedModule());
        Modules.get().add(new PlayerTp());
        Modules.get().add(new AdvancedNoFall());
        Modules.get().add(new AntiPop());

        // ---- Automation ----
        Modules.get().add(new AntiCreeper());
        Modules.get().add(new AutoShulkerBox());
        Modules.get().add(new AutoMineModule());
        Modules.get().add(new CreativeGiveModule());
        Modules.get().add(new AutoTotemToHotbar());

        // ---- Chat and information ----
        Modules.get().add(new AutoGGModule());
        Modules.get().add(new AutoMsgModule());
        Modules.get().add(new CustomPotionModule());
        Modules.get().add(new NearestPlayerHUD());
        Modules.get().add(new AutoTpaReject());

        // ---- Commands ----
        Commands.add(new TpCommand());
        Commands.add(new BlacklistCommand());
        Commands.add(new ProtectCommand());

        LOG.info(
            "Qazr Addons initialized successfully! ({} modules)",
            Modules.get().getGroup(CATEGORY).size()
        );
    }

    @Override
    public void onRegisterCategories() {
        Modules.registerCategory(CATEGORY);
    }

    @Override
    public String getPackage() {
        return "com.macekill.addon";
    }
}
