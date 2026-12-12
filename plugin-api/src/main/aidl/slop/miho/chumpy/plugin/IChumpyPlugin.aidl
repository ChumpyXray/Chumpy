package slop.miho.chumpy.plugin;

interface IChumpyPlugin {
    int apiVersion();
    String outbound();
    void start();
    String status();
}
