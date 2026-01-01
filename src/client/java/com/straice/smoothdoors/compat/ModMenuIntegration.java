package com.straice.smoothdoors.compat;

import com.straice.smoothdoors.client.ui.SddConfigScreen;
import com.terraformersmc.modmenu.api.ModMenuApi;
import com.terraformersmc.modmenu.api.ConfigScreenFactory;

public class ModMenuIntegration implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return parent -> new SddConfigScreen(parent);
    }
}
