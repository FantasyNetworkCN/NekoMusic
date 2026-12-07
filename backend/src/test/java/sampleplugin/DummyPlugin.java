package sampleplugin;

import com.neko.music.plugin.api.NekoPlugin;
import com.neko.music.plugin.api.PluginContext;

import java.nio.file.Files;
import java.nio.file.StandardOpenOption;

public final class DummyPlugin implements NekoPlugin {

    private PluginContext context;

    @Override
    public void onLoad(PluginContext context) throws Exception {
        this.context = context;
        record("load");
    }

    @Override
    public void onEnable() throws Exception {
        record("enable");
    }

    @Override
    public void onDisable() throws Exception {
        record("disable");
    }

    @Override
    public void onUnload() throws Exception {
        record("unload");
    }

    private void record(String event) throws Exception {
        Files.writeString(context.dataDirectory().resolve("events.log"), event + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
