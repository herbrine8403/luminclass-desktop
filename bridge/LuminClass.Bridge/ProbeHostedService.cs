using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;

namespace LuminClass.Bridge;

/// <summary>
/// 借托管服务的构造拿到 <see cref="IServiceProvider"/>。
///
/// ClassIsland 的插件拿不到全局容器——<c>PluginBase.Initialize</c> 只给 IServiceCollection。
/// 注册一个 IHostedService 是最稳的路子：宿主启动时会实例化它，构造函数注入的容器
/// 就是运行时真正在用的那个，反射读服务才有意义。
///
/// 0.2.3 起同时留住 <see cref="HostServices"/>：只有容器拿不到「有哪些服务类型」，
/// 光靠扫程序集又会被插件的加载上下文挡住，注册表里那一份 ServiceType 才是最准的。
/// </summary>
public sealed class ProbeHostedService : IHostedService
{
    public static IServiceProvider? Provider { get; private set; }

    public static IServiceCollection? HostServices { get; set; }

    public ProbeHostedService(IServiceProvider provider)
    {
        Provider = provider;
    }

    public Task StartAsync(CancellationToken cancellationToken) => Task.CompletedTask;

    public Task StopAsync(CancellationToken cancellationToken) => Task.CompletedTask;
}
