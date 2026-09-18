# Local image build matrix shared by CI (docker/bake-action) and humans.
#   docker buildx bake --load          # all three, loaded into the local daemon
# The smoke-test job retags these via bake `set` overrides.
group "default" {
  targets = ["ledger", "core-api", "web"]
}

target "ledger" {
  dockerfile = "Dockerfile.ledger"
  context    = "."
  tags       = ["anbarr-ledger:local"]
}

target "core-api" {
  dockerfile = "Dockerfile.core-api"
  context    = "."
  tags       = ["anbarr-core-api:local"]
}

target "web" {
  dockerfile = "Dockerfile.web"
  context    = "."
  tags       = ["anbarr-web:local"]
}
