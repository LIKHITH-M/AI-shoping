# Isolated benchmark environment loader — preserves existing dev databases (ecom_proj, ecom_catalog, Redis DB 0)
function Set-BenchmarkEnv {
    param(
        [string]$CacheType = "redis",
        [string]$RedisHost = "localhost",
        [int]$RedisPort = 6380,
        [int]$RedisDatabase = 1,
        [bool]$KafkaEnabled = $false,
        [bool]$AiEnabled = $true,
        [bool]$SeedEnabled = $true
    )
    $root = Split-Path -Parent $PSScriptRoot
    $envFile = Join-Path $root ".env"
    if (Test-Path $envFile) {
        Get-Content $envFile | ForEach-Object {
            $line = $_.Trim()
            if ($line -and -not $line.StartsWith("#") -and $line.Contains("=")) {
                $parts = $line.Split("=", 2)
                [Environment]::SetEnvironmentVariable($parts[0].Trim(), $parts[1].Trim(), "Process")
            }
        }
    }
    # Isolated PostgreSQL DB, MongoDB DB, SeaweedFS Bucket, Redis logical DB
    $env:SPRING_PROFILES_ACTIVE = "dev"
    $env:SERVER_PORT = "8081"
    $env:SPRING_DATASOURCE_URL = "jdbc:postgresql://localhost:5433/ecom_bench"
    $env:SPRING_DATASOURCE_USERNAME = "ecom_user"
    $env:SPRING_DATASOURCE_PASSWORD = "ecom_dev_pass"
    $env:MONGO_DB = "ecom_bench_catalog"
    $env:MONGODB_URI = "mongodb://ecom_mongo:ecom_mongo_pass@localhost:27018/ecom_bench_catalog?authSource=admin"
    $env:SEAWEEDFS_BUCKET = "ecom-bench-media"
    $env:CACHE_TYPE = $CacheType
    $env:REDIS_HOST = $RedisHost
    $env:REDIS_PORT = "$RedisPort"
    $env:SPRING_DATA_REDIS_DATABASE = "$RedisDatabase"
    $env:KAFKA_ENABLED = if ($KafkaEnabled) { "true" } else { "false" }
    $env:AI_SHOPPING_ENABLED = if ($AiEnabled) { "true" } else { "false" }
    $env:CATALOG_SEED_ENABLED = if ($SeedEnabled) { "true" } else { "false" }
    $env:MANUAL_CHECKOUT_ENABLED = "true"
}
