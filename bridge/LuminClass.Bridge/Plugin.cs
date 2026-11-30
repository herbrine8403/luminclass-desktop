using ClassIsland.Core.Abstractions;
using ClassIsland.Core.Attributes;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;

namespace LuminClass.Bridge;

[PluginEntrance]
public class Plugin : PluginBase
{
    private BridgeServer? _server;

    public override void Initialize(HostBuilderContext context, IServiceCollection services)
    {
        _server = new BridgeServer();
        _server.Start();

        AppDomain.CurrentDomain.ProcessExit += (_, _) =>
        {
            _server?.Dispose();
            _server = null;
        };
    }
}
