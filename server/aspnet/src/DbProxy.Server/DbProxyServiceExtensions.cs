// Copyright (c) Ice Tea Group LLC.
// Licensed under the MIT License. See LICENSE in the project root for license information.

using System;
using System.Data.Common;
using DbProxy.Server;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Routing;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.DependencyInjection.Extensions;
using Microsoft.Extensions.Options;

namespace Microsoft.Extensions.DependencyInjection
{
    /// <summary>Registration of the DbProxy service.</summary>
    public static class DbProxyServiceCollectionExtensions
    {
        /// <summary>
        /// Adds the DbProxy service. Bind <paramref name="configuration"/> (usually the "DbProxy" section) and/or
        /// configure in code; register the ADO.NET provider factories of the drivers you ship in
        /// <see cref="DbProxyServerOptions.ProviderFactories"/>.
        /// </summary>
        public static IServiceCollection AddDbProxy(this IServiceCollection services, IConfiguration? configuration = null, Action<DbProxyServerOptions>? configure = null)
        {
            var builder = services.AddOptions<DbProxyServerOptions>();
            if (configuration is not null) builder.Bind(configuration);
            if (configure is not null) builder.Configure(configure);
            builder.Validate(o =>
            {
                foreach (var (name, target) in o.Targets) ProviderAdapter.ValidateTarget(name, target);
                return true;
            });
            services.AddSingleton<SessionManager>();
            services.TryAddEnumerable(ServiceDescriptor.Singleton<IDbProxyHook, NoHook>());
            services.AddSingleton<DbProxyHandler>();
            services.AddHostedService<SessionSweeper>();
            return services;
        }

        /// <summary>Registers a hook class (singleton). Hooks run in registration order, after hooks added in code.</summary>
        public static IServiceCollection AddDbProxyHook<THook>(this IServiceCollection services) where THook : class, IDbProxyHook
        {
            services.AddSingleton<IDbProxyHook, THook>();
            return services;
        }

        /// <summary>Placeholder so that the hook enumeration always resolves; attached to no operation.</summary>
        private sealed class NoHook : IDbProxyHook
        {
            public DbProxyOperation Operations => DbProxyOperation.None;
            public System.Threading.Tasks.ValueTask BeforeAsync(DbProxyHookContext context) => default;
            public System.Threading.Tasks.ValueTask AfterAsync(DbProxyHookContext context) => default;
        }
    }
}

namespace Microsoft.AspNetCore.Builder
{
    /// <summary>Endpoint mapping of the DbProxy service.</summary>
    public static class DbProxyEndpointRouteBuilderExtensions
    {
        /// <summary>
        /// Maps the DbProxy protocol under <paramref name="pattern"/>: GET {pattern}/ (discovery),
        /// POST {pattern}/v1/{op} (operations) and OPTIONS {pattern}/v1/{op} (CORS preflight).
        /// </summary>
        public static RouteGroupBuilder MapDbProxy(this IEndpointRouteBuilder endpoints, string pattern = "/dbproxy")
        {
            var handler = endpoints.ServiceProvider.GetRequiredService<DbProxyHandler>();
            // Validate the configuration eagerly so that a bad allow-list stops the application at startup.
            _ = endpoints.ServiceProvider.GetRequiredService<IOptionsMonitor<DbProxyServerOptions>>().CurrentValue;
            var group = endpoints.MapGroup(pattern);
            group.MapGet("/", handler.InfoAsync);
            group.MapPost("/v1/{op}", (HttpContext context, string op) => handler.HandleAsync(context, op));
            group.MapMethods("/v1/{op}", new[] { HttpMethods.Options }, handler.PreflightAsync);
            return group;
        }
    }
}
