# forge-llm - LLM-controlled players for Forge

An LLM agent can pilot a Forge seat. The seat is a normal AI player whose decisions - what to do with priority,
which creatures attack, how to block, targets, modes, X, mulligans, the engine's other questions and which mana
sources pay - are handed to a `DecisionAgent`. What is still left to the built-in AI is listed under the
limitations below.

Originally written by Tim Boode (timboode's `llm-player-opencode` branch); see `CREDITS.md`. This branch drops the
opencode, OpenAI-compatible and MCP card-server transports in favour of a tiered agent (`forge.llm.tier`, below).
The stub agents (no model needed) drive the tests.

## Keeping this mergeable with upstream Forge

* The module is **almost additive**. Outside `forge-llm/` there is its line in the root `pom.xml` module list and
  a small lobby hook in forge-gui and forge-gui-desktop: `LobbySlotType.LLM`, the `LlmPlayerProvider` interface
  (found through `ServiceLoader`), and an "LLM" radio button in the desktop `PlayerPanel` that shows only when a
  provider is on the classpath. Forge built without this module behaves exactly as before.
* It extends two public forge-ai types (`LobbyPlayerAi`, `PlayerControllerAi`) and calls public engine APIs.
* Everything that reaches into forge-ai helpers written for the built-in AI (`ComputerUtilAbility`,
  `ComputerUtilMana`, `AiController.canPlaySa`...) goes through **one file**: `bridge/AiBridge.java`. If an
  upstream refactor breaks us, that is where to look first.
* Nothing in Forge refers to this module by name; deleting `forge-llm/` and its module line removes the feature (the
  lobby hook then finds no provider and offers no LLM seat).

## Layout (`forge.llm.*`)

| Package   | Role |
|-----------|------|
| `agent`   | The seam to the model: `DecisionAgent`, `AgentRequest/Choice`, `ChoiceParser` (text replies -> choice), `RecordingAgent` (transcript decorator), `TimeLimitedAgent` (bounds how long a model call may hold the game), `stub/*` (heuristic and pass-only stand-ins). |
| `action`  | **Hard logic.** `PriorityActionEnumerator` / `CombatActionEnumerator` work out what the player can legally do right now - and, for things that look usable but are not, why not. `ActionExecutor` turns a chosen action into something the engine can play. |
| `state`   | Renders the game from one player's point of view (own hand only, other zones public), the decklist, the deduced library composition, and the match log. |
| `prompt`  | `PromptBuilder` + `SystemPrompt`: a full prompt for the first decision of a session, small delta prompts afterwards. |
| `context` | `ContextManager`: the memory lifecycle (below). Pure strings + `DecisionAgent`, no game types. |
| `control` | `PlayerControllerLlm` / `LobbyPlayerLlm` (the integration point), `PriorityGate` (when is the model worth waking), `LlmPlayerConfig`, `LlmStats`. |
| `bridge`  | `AiBridge` - the only coupling to forge-ai internals. |
| `tier`    | `TieredAgent`: routes each decision between Jev (`JevClient`, `JevDecider`), Haiku and Opus (`ClaudeTier`), with `TierSettings` and `TierStats`. |
| `lobby`   | `LlmSeatProvider`: the LLM seat in Forge's own lobby, set up from `llm.properties`. |
| `run`     | `PlayVsLlm` (**play in the Forge GUI** against LLM opponents), `LlmMatchRunner` (headless games, modelled on `forge sim`), plus the shared `RunOptions`, `MatchSetup`, `DeckSource`, `Format`, `Seat`, `GameLauncher`. |

## How a decision flows

1. The engine asks the seat for priority (`chooseSpellAbilityToPlay`) / attackers / blockers.
2. **Hard logic first.** The enumerator lists every legal land/spell/ability (timing, zone, costs payable,
   legal target exists). Nothing legal besides passing -> pass automatically, **the model is never called**.
3. **Gate.** `PriorityGate` decides whether the situation merits a call: all own-turn steps by default; on
   opponents' turns only when something of theirs is on the stack, or in the declare-attackers /
   declare-blockers / end-step windows. A per-turn budget caps runaway calls.
4. The prompt is built: the **numbered legal actions**, plus a **"CANNOT DO RIGHT NOW"** list with engine-
   derived reasons ("cannot pay {2}{B} (2 untapped mana sources...)", "sorcery-speed: only usable during your
   own main phase", "no legal target").
5. The agent answers with action ids. Answers are validated (ids exist, attacks/blocks are legal under the
   combat rules); an invalid answer is sent back with the problem spelled out (`maxRetries`).
6. The action is executed. After it resolves the engine asks for priority again, so the **action list is
   recomputed from the new game state every single time**.
7. Any trouble - agent exception or timeout (`decisionTimeoutSeconds`), no valid answer, an action the engine
   refuses - falls back to the built-in AI's own decision. A broken model can slow a game but never wedge it.
   Because the built-in AI reports success even when it failed to play something, an action counts as played
   only if the game state actually changed; one that fails twice in a turn is not offered again that turn.

## Context / memory lifecycle

* **Own turn:** one session stays open; the first prompt is complete (rules, memory, full decklist, deck
  minus seen cards = library contents, whole match log, board, card texts), later prompts are deltas (new
  log lines, current board, new options).
* **After the turn:** the transcript is compressed (`DecisionAgent.summarize`) into `previousTurnSummary`,
  replacing the previous one (which is handed to the summarizer so memory carries forward).
* **Opponents' turns:** responses use a separate session whose context is the last-turn summary. Instant-
  speed activity is logged separately.
* **When the next own turn begins:** that instant-speed log is compressed into `instantSummary`; both
  summaries go into the first prompt of the new turn (and the instant summary is folded into the turn
  summary when that turn ends).

## The tiered agent

Three models play one seat:

| Tier | Model | Gets |
|------|-------|------|
| Decider | TypeSafe Jev (`jev-latest`, or `typesafe/jev-1.14` through AI/ML API) | every decision first, as typed questions over a self-contained snapshot of the game |
| Reviewer | `claude-haiku-5-5`, low effort | what Jev is unsure of (below the confidence threshold, default 0.7), cannot express, or misses its 3 s deadline on |
| Strategist | `claude-opus-5-5`, high effort | priority with an opponent's spell or ability on the stack, whatever Haiku passes up or fails on (20 s deadline), and re-asks of rejected answers |

If Opus fails or misses its 120 s deadline, Forge's own AI makes that decision. `--wait-for-model` removes every
deadline. Haiku and Opus each keep one conversation per session; decisions another tier answered are replayed to
them, with what was chosen, ahead of their next prompt. Opus requests opt in to the API's server-side refusal
fallback (`fallbacks: "default"`), so a declined request is retried on another model by the API. Haiku also writes
the end-of-turn summaries.

Keys come from the environment: `ANTHROPIC_API_KEY`, and `JEV_API_KEY` (or `TYPESAFE_API_KEY`). Without a Jev key,
or with `--jev off`, Haiku takes Jev's place. Options: `--jev-provider typesafe|aiml`, `--jev-threshold`,
`--strategist-model/-effort`, `--reviewer-model/-effort`, `--first-tier priority=decider,attack=reviewer,...`,
`--stack-tier`, `--wait-for-model`.

## Running it

Needs JDK 17+ (`JAVA_HOME` is used when set) and the Forge build. Build once from the repository root, then use the
launch scripts in `forge-llm/scripts` - below, `llm` stands for `forge-llm/scripts/llm.cmd` on Windows and
`forge-llm/scripts/llm.sh` elsewhere:

```
mvn -pl forge-llm -am compile                       # also writes forge-llm/target/classpath.txt for the scripts

llm play  [options]               # play in the Forge window against LLM opponents (below)
llm run   [options]               # headless games: results, statistics, --transcript <dir>
llm forge                         # Forge itself, with an LLM seat in the lobby (below)
llm compare [options]             # the same games under several agent settings, side by side (below)

mvn -pl forge-llm -am test                          # unit + integration tests
```

Options are shared by both (`forge.llm.run.RunOptions` documents them): `--format constructed|commander`,
`--seats human,llm,ai,ai`, `--deck1 .. --deckN` (a .dck file, a name from your Forge deck library, or `random`),
`--agent tiered|heuristic|pass`, `--seed`, `--transcript <dir>` (every prompt the model saw and every answer). Seats without a deck get a random deck that ships with Forge
(the 180 commander precons for Commander).

## Playing a game against the LLM yourself (Commander or Constructed)

```
llm play --deck1 "<your deck>"
llm play --list-decks                    # names to use for --deck1 (marks decks that cannot be played)
llm play --seats human,llm,llm,ai --deck1 "<your deck>"
```

This opens the normal Forge window and starts a match straight away with you in your seat; the other seats are LLM-
or AI-driven. Defaults: Commander, seats `human,llm,ai,ai`, the tiered agent (`llm run` defaults to the heuristic stub).
Exactly one seat must be `human`. `--format constructed` plays a normal 1v1 (`--seats human,llm`).

Things to expect: the opponent's turns look like the built-in AI's but with pauses while the model thinks.
Add `--transcript out/` to read afterwards what each LLM seat was shown and what it answered. It does not
touch Forge's own lobby or any Forge source: it starts the desktop application the way `forge.view.Main` does and hands
a ready-made table to Forge's `HostedMatch`.

## Plans

The strategist (Opus) writes a **game plan** at the seat's first decision of the game and a **turn plan** at the
first decision of each own turn from the first main phase on, so the plan sees the card drawn. Each is made from a
self-contained view of the game: the decklist, what is left in the library, memory, recent events and the board.
Both go into every later prompt and into the state Jev reads, and the reviewer is told to follow them unless the
board has changed. That costs one Opus call per game plus one per own turn. `--plans off` (or `plans = off` in
`llm.properties`) turns them off. A plan that fails is skipped, and play goes on without it.

## The engine's other questions, and mana

Besides priority, attacks and blocks, the agent answers the questions the engine raises along the way, each as a
CHOICE decision with numbered options:

* keep or mulligan, and which cards go to the bottom;
* the modes of a modal spell and the value of X for a spell or ability the agent chose to play (when the X it picks
  invalidates the built-in AI's targets, it picks them again);
* targets left invalid, and the targets of a spell whose targets another player chooses;
* numbers, colors and yes-or-no questions ("pay this?", optional triggers);
* cards and players for an effect, sacrifices, discards (also to hand size), scry and surveil.

Mana: when more sources are available than the built-in AI would tap, the agent is shown every source with what it
makes and one way that pays, and picks which to tap. The AI then taps exactly those (choosing the mana abilities and
colors) while every other source is held back. A pick that cannot pay is refused with the reason and asked again.

These questions are put to the agent only on the game thread of a real game, never from the built-in AI's lookahead
or simulations. Each falls back to the built-in AI if the agent fails. `--choices off` and `--mana off` (or
`choices = off` / `mana = off` in `llm.properties`) give them back to the built-in AI.

## Shadow mode

`--shadow on` (or `shadow = on` in `llm.properties`) lets the built-in AI play the LLM seat while the agent is still
asked every priority, attack and block decision. Its answers are logged next to what the AI did and counted, and the
statistics line ends with the agreement rate ("shadow agreement: priority 41/63, attacks 7/9, blocks 4/5"). The
engine's other questions and mana stay with the AI. Use it to read the model's decisions against a known baseline with
`--transcript`, without the model's mistakes changing the game. Model calls are made and billed as usual.

## Comparing settings: `llm compare`

`llm compare` plays the same games under several settings of the LLM seat and prints one line per setting: games,
LLM wins, draws, fallback rate (decisions the built-in AI had to make) and estimated cost per game. Every setting gets
the same seats, decks and random seeds, so the difference is the agent's.

```
llm compare --deck1 mydeck --deck2 random --games 10 --seed 7
llm compare --variants "jev-first:agent=tiered;haiku-only:agent=tiered,jev=off;opus-max:strategist-effort=max"
```

The default compares `jev-first` (the tiered agent as configured) with `haiku-only` (`jev=off`). A variant is
`name:key=value,...` with the same keys as the options above; variants are separated by `;`. `--games` defaults to 2,
`--timeout` (seconds per game) to 900. A setting that cannot start (a missing key) is listed as "not run" with the
reason. The cost is estimated from the token counts and the prices in `forge.llm.tier.Pricing`; it reads "unknown"
when a model in use has no price there.

**Every game of a comparison makes real, billed model calls for each variant.** Ten games, two variants, is twenty
games.

## The LLM seat in Forge's lobby

`llm forge` starts Forge as usual, with this module on the classpath. Each seat in the Constructed lobby then has an
**LLM** option beside Human and AI, for any format or variant the lobby offers. The seat plays like an AI seat whose
decisions go to the model; Forge AI takes over any decision the model fails to make.

The seat's settings are the options above, without the leading dashes, in `llm.properties` in Forge's user
directory (the folder with your decks and preferences). With no file, the seat is the tiered agent with its defaults.
The keys come from `ANTHROPIC_API_KEY` and `JEV_API_KEY`, or from the file:

```
# <Forge user directory>/llm.properties
anthropic-api-key = ...
jev-api-key = ...
# jev = off
# strategist-effort = max
# first-tier = attack=reviewer,block=reviewer
# wait-for-model = true
```

If the seat cannot start (no Anthropic key, a bad setting), Forge says why and the built-in AI plays that seat.

## Commander and multiplayer

LLM seats work in Commander (and any other number of seats) the same way as in a 1v1:

* The table is set up as Forge's lobby does it (base game type Constructed + the Commander variant): 40 life, a command
  zone, commander damage and commander tax are the engine's.
* Prompts add what a Commander player needs to see: the rules reminder and the number of opponents, every player's
  commander with its zone and how often it was cast (and so the extra `{2}` per cast), the commander damage each player
  has taken from which commander (21 is lethal), the commander section of the decklist, and the engine's own bookkeeping
  cards are hidden from the command zone.
* Casting a commander from the command zone is a normal option in the action list; the tax is noted on it and is already
  part of the "can you afford it" check.
* Attacks offer every opponent (and planeswalker) as a defender per creature; blocks only list attackers that attack
  you. Options are annotated where the engine's rules would otherwise reject an answer: creatures that must attack, and
  attackers that can only be blocked by two or more creatures together.
* Identical offers (a commander castable through two permissions) are listed once.

Commander tables are far larger than a 1v1 prompt-wise (three opponents' boards): use a large-context model for real
games; with a 16k local model the compact-prompt restart will fire often.

## Tests

* `ChoiceParserTest`, `PriorityGateTest`, `ContextManagerTest` - pure unit tests.
* `RunOptionsTest` - command-line parsing, seats, defaults, the plan/choice/mana switches.
* `LlmCompareTest`, `PricingTest` - the variant syntax, the comparison table, prices and the cost of a game.
* `LlmGameIntegrationTest` - complete games on the real engine: every offered action executes, the agent is
  never asked when only passing is possible, prompts/sessions/memory have the designed shape, and a throwing
  or garbage-answering agent degrades to the built-in AI without wedging the game; mulligans, mana and other
  choices reach the agent and stop when switched off; in shadow mode the built-in AI plays and only the answers are
  compared; a comparison plays every variant on the same games and reports a variant that cannot start.

## MVP limitations (by design, listed so they are not surprises)

* Targets: abilities with exactly one target get one action per legal target, chosen by the agent. Other targets
  are set by the built-in AI helper; where it leaves an ability without valid targets, the agent is asked to pick
  them. Kicker, buyback and other optional costs, and damage divided as you choose, are still the built-in AI's.
* Mana: the agent picks the sources, the built-in AI picks which mana ability and color each one uses. Convoke,
  delve, improvise and similar ways of paying are the built-in AI's.
* Not every engine question goes to the agent: ordering triggers and blockers, choosing a card name or a creature
  type, piles, votes and a few rarer ones are the built-in AI's. Questions with more than 21 numbers are too.
* Only Constructed and Commander are set up by the runner/launcher (Oathbreaker, Brawl, Planechase, ... are not). Teams are not supported.
* A game with an LLM seat in the GUI has no "thinking" indicator beyond Forge's normal priority highlight.
* Card text in prompts comes from the card scripts (Oracle text).

## Things worth knowing about real models

* **AI simulation copies.** Opposing AIs that simulate copy the running game; `LobbyPlayerLlm` recognises
  such copies (created while the real game is live) and gives them the plain AI controller, so simulated
  games never reach the model.
* **Hidden information.** Prompts contain your own hand and public zones only; opponents' face-down cards
  are shown without ids, and cards you cannot look at (e.g. exiled face down by an opponent) are not
  subtracted from the "cards still in your library" list.
* **Prompt size.** The full prompt includes the whole match log (`LlmPlayerConfig.maxLogLines`, default
  unlimited). Cap it for very long games.
* **Wall-clock.** A simulated turn costs several agent calls; `maxConsultationsPerTurn` and the gate windows
  in `LlmPlayerConfig` are the knobs, and `decisionTimeoutSeconds` bounds each call.
