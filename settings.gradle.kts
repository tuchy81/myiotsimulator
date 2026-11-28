rootProject.name = "myiotsimulator"

include(
    "contracts",
    "edge:collector",
    "edge:uplink",
    "edge:cmd-stub",
    "site:bridge",
    "site:site-admin",
    "hub:hub-service",
    "sim:plc-sim",
)
