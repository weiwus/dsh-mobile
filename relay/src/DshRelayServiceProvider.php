<?php

declare(strict_types=1);

namespace Weiwus\DshRelay;

use Illuminate\Support\ServiceProvider;

class DshRelayServiceProvider extends ServiceProvider
{
    public function register(): void
    {
        $this->mergeConfigFrom(__DIR__ . '/../config/dsh-relay.php', 'dsh-relay');
    }

    public function boot(): void
    {
        if ($this->app->runningInConsole()) {
            $this->commands([RelayServeCommand::class]);
        }

        $this->publishes([
            __DIR__ . '/../config/dsh-relay.php' => config_path('dsh-relay.php'),
        ], 'dsh-relay-config');
    }
}
