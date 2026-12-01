using Microsoft.Extensions.Hosting;

namespace LuminClass.Bridge;

/// <summary>
/// 借托管服务的构造拿到 <see cref="IServiceProvider"/>。
///
/// ClassIsland 的插件拿不到全局容器——<c>PluginBase.Initialize</c> 只给 IServiceCollection。
/// 注册一个 IHostedService 是最稳的路子：宿主启动时会实例化它，构造函数注入的容器
/// 就是运行时真正在用的那个，反射读服务才有意义。
/// </summary>
public sealed class ProbeHostedService : IHostedService
{
    public static IServiceProvider? Provider { get; private set; }

    public ProbeHostedService(IServiceProvider provider)
    {
        Provider = provider;
    }

    public Task StartAsync(CancellationToken cancellationToken) => Task.CompletedTask;

    public Task StopAsync(CancellationToken cancellationToken) => Task.CompletedTask;
}
