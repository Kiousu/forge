# Credits

forge-llm is licensed under the GNU GPL v3, like the rest of Forge.

## Tim Boode (https://github.com/timboode/forge, branch `llm-player-opencode`)

The module was started from Tim Boode's work and keeps his commits with him as author. From it come the controller
(`PlayerControllerLlm`, `LobbyPlayerLlm`, `PriorityGate`), the action enumerators and executor, the game-state
renderer, the prompt and session design, the context and memory lifecycle, the bridge to the built-in AI, the
headless runner and the GUI launcher, and the tests. His opencode, OpenAI-compatible and MCP card-server transports
and the rules-lookup option were removed on this branch, where a tiered Claude and Jev agent takes their place.

## Code taken from other forks

Files or parts copied from other forks name their source in a comment at the top of the file and are listed here.
