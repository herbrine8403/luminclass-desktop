using ClassIsland.Core.Abstractions;
using ClassIsland.Core.Attributes;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using System.Net.Sockets;

namespace LuminClass.Bridge;

/// <summary>
/// 插件入口。
///
/// 只做两件事：注册一个托管服务（借此拿到 IServiceProvider），起一个本机 TCP 服务。
/// 端口被占说明上一次没退干净，这时静默失败而不是抛异常——
/// 插件异常会弹到 ClassIsland 的插件管理页，把老师吓一跳不值当。
/// </summary>
[PluginEntrance]
public class Plugin : PluginBase
{
    private BridgeServer? _server;

    public override void Initialize(HostBuilderContext context, IServiceCollection services)
    {
        // 宿主这一份注册表里有 ClassIsland 自己的服务类型（ILessonsService 等），
        // 留着它，读状态时按 ServiceType 精确取，不必去猜实现类叫什么。
        ProbeHostedService.HostServices = services;

        services.AddHostedService<ProbeHostedService>();

        _server = new BridgeServer();
        try
        {
            _server.Start();
        }
        catch (SocketException)
        {
            // 端口占用：多半是上一进程未释放，交给系统回收
        }

        AppDomain.CurrentDomain.ProcessExit += (_, _) =>
        {
            _server?.Dispose();
            _server = null;
        };
    }
}
