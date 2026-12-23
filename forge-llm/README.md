# forge-llm - LLM-controlled players for Forge

An LLM agent can pilot a Forge seat. Every decision of that seat is handed to a `DecisionAgent`: what to do with
priority, attacks, blocks, combat damage, targets, modes, X, optional and additional costs, which mana pays, mulligans,
triggers, and every other question the engine asks. **Forge's built-in AI decides nothing for the seat.** When the
model cannot decide, it is tried again (below), and then the person running the game is asked what to do.
`NoBuiltInAiTest` fails if any decision could reach the AI.

Originally written by Tim Boode (timboode's `llm-player-opencode` branch); see `CREDITS.md`. This branch drops the
opencode, OpenAI-compatible and MCP card-server transports in favour of a tiered agent (`forge.llm.tier`, below).
The stub agents (no model needed) drive the tests.

## Keeping this mergeable with upstream Forge

* The module is **almost additive**. Outside `forge-llm/` there is its line in the root `pom.xml` module list and
  a small lobby hook in forge-gui and forge-gui-desktop: `LobbySlotType.LLM`, the `LlmPlayerProvider` interface
  (found through `ServiceLoader`), and an "LLM" radio button in the desktop `PlayerPanel` that shows only when a
  provider is on the classpath. Forge built without this module behaves exactly as before.
* It extends two public forge-ai types (`LobbyPlayerAi`, `PlayerControllerAi`), because other parts of Forge expect a
  computer seat to be one, and overrides every decision method of the controller. Nothing else from forge-ai is used.
* What may be played, what may be targeted and what mana could pay come from the engine's rules code, through
  `bridge/Rules.java` and `bridge/ManaPlanner.java`. Spells and abilities are played through the engine's own
  `PlaySpellAbility` (the path a human's clicks take), which asks the controller every question along the way.
* Nothing in Forge refers to this module by name; deleting `forge-llm/` and its module line removes the feature (the
  lobby hook then finds no provider and offers no LLM seat).

## Layout (`forge.llm.*`)

| Package   | Role |
|-----------|------|
| `agent`   | The seam to the model: `DecisionAgent`, `AgentRequest/Choice`, `ChoiceParser` (text replies -> choice), `RecordingAgent` (transcript decorator), `TimeLimitedAgent` (bounds how long a model call may hold the game), `stub/*` (heuristic and pass-only stand-ins). |
| `action`  | **Hard logic.** `PriorityActionEnumerator` / `CombatActionEnumerator` work out what the player can legally do right now - and, for things that look usable but are not, why not. The controller plays a chosen action through Forge's own `PlaySpellAbility`, the path a human click takes. |
| `state`   | Renders the game from one player's point of view (own hand only, other zones public), the decklist, the deduced library composition, and the match log. |
| `prompt`  | `PromptBuilder` + `SystemPrompt`: a full prompt for the first decision of a session, small delta prompts afterwards. |
| `context` | `ContextManager`: the memory lifecycle (below). Pure strings + `DecisionAgent`, no game types. |
| `control` | `PlayerControllerLlm` / `LobbyPlayerLlm` (the integration point), `AnsweringController` (the engine's other questions), `LlmCostDecision` (paying costs), `PriorityGate` (when is the model worth waking), the failure resolvers, `LlmPlayerConfig`, `LlmStats`. |
| `bridge`  | `Rules` (rules questions the engine answers without any AI) and `ManaPlanner` (which mana sources can pay a cost). No forge-ai code decides anything. |
| `log`     | `EventLog`: the per-game log written with `--log-dir` (below). |
| `tier`    | `TieredAgent`: routes each decision between Jev (`JevClient`, `JevDecider`), Haiku and the strategist (`ClaudeTier`), with `TierSettings` and `TierStats`. |
| `lobby`   | `LlmSeatProvider`: the LLM seat in Forge's own lobby, set up from `llm.properties`. |
| `run`     | `PlayVsLlm` (**play in the Forge GUI** against LLM opponents), `LlmMatchRunner` (headless games, modelled on `forge sim`), plus the shared `RunOptions`, `MatchSetup`, `DeckSource`, `Format`, `Seat`, `GameLauncher`. |

## How a decision flows

1. The engine asks the seat for priority (`chooseSpellAbilityToPlay`) / attackers / blockers.
2. **Hard logic first.** The enumerator lists every legal land/spell/ability (timing, zone, costs payable,
   legal target exists). Nothing legal besides passing -> pass automatically, **the model is never called**.
3. **Gate.** `PriorityGate` decides whether the situation merits a call: all own-turn steps by default; on
   opponents' turns only when something of theirs is on the stack, or in the declare-attackers /
   declare-blockers / end-step windows. A per-turn budget caps runaway calls. On its own turn the seat is also
   asked while its own spell or ability is on top of the stack and it could act first (`autoPassOnOwnStackItem`
   in `LlmPlayerConfig` lets those resolve unasked).
4. The prompt is built: the **numbered legal actions**, plus a **"CANNOT DO RIGHT NOW"** list with engine-
   derived reasons ("cannot pay {2}{B} (2 untapped mana sources...)", "sorcery-speed: only usable during your
   own main phase", "no legal target").
5. The agent answers with action ids. Answers are validated (ids exist, attacks/blocks are legal under the
   combat rules); an invalid answer is sent back with the problem spelled out (`maxRetries`).
6. The action is executed. After it resolves the engine asks for priority again, so the **action list is
   recomputed from the new game state every single time**.
7. When the model cannot decide:
   * A failed call (an error, a timeout after `decisionTimeoutSeconds`, an unreachable model) is tried again up to
     `--retries` times (default 10), waiting `--retry-delay` ms (default 1000) before the first retry and twice as
     long before each next one, at most 60 s.
   * A failure that trying again cannot fix (a rejected API key, a model name that does not exist, a request the
     server refuses, a reply cut off at the output limit) is not tried again: the person is asked at once.
   * An answer that breaks the rules is sent back with the problem spelled out, up to `--max-retries` times.
     An empty answer to a priority question is not one of those: it is read as a pass.
   * After that, the person running the game is asked: try the model again (another round), make this one decision
     themselves, use the fixed rules-legal default (pass, no attack, the minimum, the first option), or concede. In
     Forge's window this is a dialog; in a headless run started from a terminal it is asked there. With nobody to ask
     (a headless run without a terminal), the seat concedes. `--on-failure default` or `--on-failure concede` answers
     without asking.

   An action counts as played only if the game state actually changed; one that fails twice in a turn is not
   offered again that turn.

## Context / memory lifecycle

* **Own turn:** one session stays open; the first prompt is complete (rules, memory, full decklist, deck
  minus seen cards = library contents, whole match log, board, card texts), later prompts are deltas (new
  log lines, current board, new options).
* **After the turn:** the turn's notes (each decision and the reason given for it, as written at the time)
  become `previousTurnNotes`, replacing those of the turn before. No model retells them: the match log already
  holds what happened, and a model-written summary of the notes got cards and plays wrong. A prompt holds at
  most 12,000 characters of them (2,000 in the snapshot Jev gets and in a compact prompt): a turn of very many
  decisions is cut to its most recent notes, whole lines only, and says how many were left out.
  The turn plan itself stays in the prompts, as "Plan from your last turn", until the seat's next turn begins:
  what it says about blocking and about what to keep is not in the notes.
* **Blocks:** the block question says what the attack deals if nothing blocks and, after each option, which of
  the two creatures dies (`CombatMath`: power, toughness, marked damage, first strike, double strike,
  deathtouch, trample, indestructible; nothing else). That arithmetic is the one thing the seat is given beyond
  the rules and the state of the game; the block itself is the model's decision and stands whatever it costs.
* **Opponents' turns:** responses use a separate session whose context is the notes of the last own turn.
  Instant-speed activity is noted separately.
* **When the next own turn begins:** those instant-speed notes become `instantNotes`, unedited; both sets of
  notes go into the first prompt of the new turn (and the instant-speed ones join the turn's notes when that
  turn ends).

## The tiered agent

Two models play one seat by default, Jev and the strategist. The reviewer is asked only with `--plan-continues off`
(see "plan-continues" below): with it on, which is the default, everything the table gives the reviewer goes to the
strategist.

| Tier | Model | Gets |
|------|-------|------|
| Decider | TypeSafe Jev (`jev-latest`, or `typesafe/jev-1.14` through AI/ML API) | every decision first, as typed questions over a self-contained snapshot of the game |
| Reviewer | `claude-haiku-5-5`, low effort | what Jev is unsure of (below the confidence threshold, default 0.8), cannot express, or misses its 3 s deadline on; and priority with an opponent's spell or ability on the stack, which skips Jev (`--stack-tier strategist` sends those straight to the strategist) |
| Strategist | `claude-sonnet-5-5` by default (`--strategist-model claude-opus-5-5` for Opus, at twice the price), xhigh effort (output limit 64,000 tokens, thinking included) | the game plan and the turn plans, every decision before the first turn (a companion, who plays first, a mulligan, the cards to put back), a value for X that could be 5 or more (`--strategist-x-from`; asked once, for the number, and played as answered), whatever Haiku passes up or fails on (20 s deadline), and re-asks of rejected answers |

If the strategist fails or misses its 300 s deadline, that try of the decision has failed, and it is tried again as described above. `--wait-for-model` removes every
deadline. Haiku and the strategist each keep one conversation per session; decisions another tier answered are replayed to
them, with what was chosen, ahead of their next prompt. The strategist's requests opt in to the API's server-side refusal
fallback (`fallbacks: "default"`), so a declined request is retried on another model by the API.

Keys come from the environment: `ANTHROPIC_API_KEY`, and `JEV_API_KEY` (or `TYPESAFE_API_KEY`). Without a Jev key,
or with `--jev off`, the reviewer's tier takes Jev's place: the strategist by default, so every decision is a
strategist call, and Haiku with `--plan-continues off`.

Jev through OpenRouter (an OpenRouter API key, no waitlist): `--jev-provider openrouter` (or `jev-provider = openrouter`
in `llm.properties`) sends Jev's questions to `https://openrouter.ai/api/v1/systemone` with the model
`typesafe/jev-1.14`; the key is `JEV_API_KEY`, or `OPENROUTER_API_KEY` if that is unset (or `jev-api-key` in the file).
A Jev key that is itself an OpenRouter key (it starts with `sk-or-`) chooses OpenRouter without the option.
OpenRouter reports what each call cost, and that figure replaces the estimate. `--jev-base-url`, `--jev-path` and
`--jev-model` point Jev anywhere else.

Options: `--jev-provider typesafe|aiml|openrouter`, `--jev-threshold`,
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
`--agent tiered|heuristic|pass`, `--seed`, `--transcript <dir>` (every prompt the model saw and every answer),
`--log-dir <dir>` (a full log of each game, below),
`--retries N`, `--retry-delay <ms>`, `--on-failure ask|default|concede` (what happens when the model cannot decide, below). Seats without a deck get a random deck that ships with Forge
(the 180 commander precons for Commander).

## The game log: `--log-dir`

`--log-dir logs/` (or `log-dir = ...` in `llm.properties` for the lobby seat) writes a full record of every game, so
you can follow how the model played a turn. Each run gets a folder `logs/<date>-<time>/` with two files per game:
`game-N.jsonl`, one JSON object per line, and `game-N.log`, the same entries as readable text. `llm compare` writes
one folder per variant. Entries are numbered and in the order they happened; each carries the turn, the phase, whose
turn it is and, where it belongs to a seat, the seat:

| Kind | What it records |
|------|-----------------|
| `game` | Forge's own game log: spells, abilities, combat, damage, life, phases. |
| `request` | A question put to the agent: the decision type, the question, the numbered options, how many to pick, the attempt number and the full prompt. |
| `answer` / `refused` | The agent's pick (ids and the options they mean), its reasoning and how long it took; a refused answer says what was wrong with it. |
| `played` / `not-played` | Whether the chosen spell or ability really went on the stack. |
| `auto-pass` | Priority passed without asking the model, and why (nothing legal, or the gate's reason). |
| `model-call` | One call to one model (tiered agent): tier, model, milliseconds, tokens in and out, cache reads and writes, cost, and what it was shown. For Jev also its confidence and whether its answer stood or went to the reviewer; for the reviewer and strategist their answer, reason and any escalation; plans with their text. |
| `model-error` | A failed model call: the error, how many in a row, the retries left and the wait before the next. |
| `default` | A decision made by the fixed rules-legal default instead of the model. |
| `ask-person` / `person-answered` | The model kept failing and you were asked what to do, and your answer. |
| `players`, `game-start`, `game-end` | The seats, and the outcome. |

The log holds the full prompts, so a long Commander game runs to megabytes. It never holds API keys.

### Going on from a point in a logged game

`llm run ... --resume-log <game-N.jsonl> --resume-before-seq <event number>` plays a logged game again up to that
event and lets the agent go on from there. Give the same `--seed`, `--seats`, `--format` and decks as the logged game.
Every decision and plan the log holds before the event is answered from the log, with no model call (the turn
summaries an older log holds are passed over: the seat asks for none); with the
same answers the game asks the same questions in the same order. Each decision is checked against the log (same
session, same options), and a game that leaves the logged one before the point is stopped. Sessions are per turn, so a
point at the start of a turn hands every model a fresh session with the full context. The new game writes its own log.

## Playing a game against the LLM yourself (Commander or Constructed)

```
llm play --deck1 "<your deck>"
llm play --list-decks                    # names to use for --deck1 (marks decks that cannot be played)
llm play --seats human,llm,llm,ai --deck1 "<your deck>"
```

This opens the normal Forge window and starts a match straight away with you in your seat; the other seats are LLM-
or AI-driven. Defaults: Commander, seats `human,llm,ai,ai`, the tiered agent (`llm run` defaults to the heuristic stub).
Exactly one seat must be `human`. `--format constructed` plays a normal 1v1 (`--seats human,llm`).

Things to expect: the LLM opponent's turns look like any computer opponent's, with pauses while the model thinks.
Add `--transcript out/` to read afterwards what each LLM seat was shown and what it answered. It does not
touch Forge's own lobby or any Forge source: it starts the desktop application the way `forge.view.Main` does and hands
a ready-made table to Forge's `HostedMatch`.

## Plans

The strategist writes a **game plan** at the seat's first decision with cards in hand (the choice of who
plays first comes before the opening hand is dealt, so the plan waits for the mulligan decision and sees the hand)
and a **turn plan** at the first decision of each own turn, whichever step that is, so a seat that acts in its upkeep
acts with a plan. A plan made before the first main phase did not see the card drawn: it is made again at the first
decision from the first main phase on, and the strategist is told so. In another player's turn the seat would
otherwise play from the plan of its own last turn, written before that player did anything (and through that player's
extra turns it never gets a turn of its own to plan in): so at its first priority decision of such a turn with
something other than a pass to choose, the strategist writes a **response plan** for the rest of that turn, with the
decision and its options in view (`--response-plans off` turns these off). Every plan is made at a decision, and the
strategist answers that decision in the same call: its reply holds the plan, a reason and the chosen ids, the seat
plays the choice without asking another model, and the two Claude tiers are told what was chosen so their conversations
stay complete. An answer the game refuses goes to the usual models. `--plan-decides off` makes plans advice only.

**plan-continues.** With `--plan-continues on` (the default) the strategist takes the reviewer's place, and the
reviewer is never asked. `--plan-continues off` (or `plan-continues = off` in `llm.properties`) brings the three-tier
route of the table back. A plan is not a call of its own: it is a turn of the strategist's conversation for that turn of the game. What
Jev is sure of it still answers; what it is unsure of, and an opponent's spell on the stack, go to the conversation that
holds the plan, so the model answers with the reasoning behind its plan in front of it. Those answers run at a lower
effort (`--continue-effort`, `low` by default), set by a message of its own so that the conversation stays cached; a
second plan in the same turn runs at the strategist's own effort again. A session can be without a plan: in another
player's turn one is made only at a priority decision with something to respond with, so a block or a forced choice
can come first, and a plan can fail. There the strategist answers what Jev is unsure of at its own effort. It needs
plan-decides on (without it no session has a plan in its conversation) and a model with per-message effort (Sonnet
5.5, Opus 5.5 or later), and it costs more: each such answer is a strategist call.

If the strategist cannot be reached, in either mode, no other model decides in its place: that try of the decision has
failed and is tried again as described above.
Each is made from a
self-contained view of the game: the decklist, what is left in the library, memory, recent events and the board.
Both go into every later prompt and into the state Jev reads, and the reviewer is told to follow them unless the
board has changed. That costs one strategist call per game plus one per own turn, and a second one in each own turn that has a decision before its
first main phase (about half the turns in the games played so far), and one in each turn of another player in which
the seat has a response to choose (3 such turns in each logged one-on-one game, 16 in 31 table turns of a logged
four-seat Commander game). `--plans off` (or `plans = off` in
`llm.properties`) turns them off. A plan that fails is skipped, and play goes on without it.

## Playing spells, costs and mana

A chosen spell or ability is played through the engine's `PlaySpellAbility`, the path a human's clicks take, and each
question on the way goes to the agent: which version of the spell (alternative costs), optional costs such as kicker,
modes, X (offered up to the mana the seat looks able to pay), targets (a target named with the priority action is used
without asking again; damage "divided as you choose" is split by the agent), additional costs (sacrifice, discard,
tap, exile... - `control/LlmCostDecision.java`, adapted from Forge's human cost code), convoke and delve, and the mana.
Costs of the ability the agent chose are paid without asking "pay this?" again; costs of effects ("unless you pay")
are asked.

Mana is paid the way a human pays it: the agent is shown every mana ability that could help, one option per color it
can make, plus mana already in the pool, with one way that pays marked, and picks what to use in order. It is asked
again until the cost is paid. Giving the payment up is an option of its own; an answer that picks nothing is asked
again. Sources that need mana themselves (Signets, filter lands) are offered too; using one asks for its own cost as a payment of its own. The picks are used in this order:
mana for a color the cost still needs, then sources that cost mana (paid from what is still untapped), then the rest.

## The engine's other questions

Triggered abilities (their order, whether to use a "you may" trigger, their targets), mulligans, combat damage
assignment among blockers and with trample, choices of cards, players, numbers, colors, types, card names, piles,
votes, dice, scry and surveil, sacrifices, discards and the rest each go to the agent as a CHOICE decision with
numbered options (`control/AnsweringController.java` holds most of them). Questions that other players' AIs ask while
they look ahead (on their own threads or in simulated copies of the game) are not decisions of this game and get the
fixed default (counted as `hypothetical`).

## Comparing settings: `llm compare`

`llm compare` plays the same games under several settings of the LLM seat and prints one line per setting: games,
LLM wins, draws, fallback rate (decisions the model did not make) and estimated cost per game. Every setting gets
the same seats, decks and random seeds, so the difference is the agent's.

```
llm compare --deck1 mydeck --deck2 random --games 10 --seed 7
llm compare --variants "jev-first:agent=tiered;haiku-only:agent=tiered,jev=off;opus-max:strategist-effort=max"
```

The default compares `jev-first` (the tiered agent as configured) with `haiku-only` (`jev=off`). A variant is
`name:key=value,...` with the same keys as the options above; variants are separated by `;`. `--games` defaults to 2,
`--timeout` (seconds per game) to no limit for a variant that uses real models and to 900 for a stub agent; a game
stopped by the limit is counted under "cut off", not as a draw. A setting that cannot start (a missing key) is listed as "not run" with the
reason. The cost is estimated from the token counts and the prices in `forge.llm.tier.Pricing`; it reads "unknown"
when a model in use has no price there.

A model failure in a comparison is asked about on the terminal; without one the seat concedes that game (or pass
`--on-failure default`).

**Every game of a comparison makes real, billed model calls for each variant.** Ten games, two variants, is twenty
games.

## The LLM seat in Forge's lobby

`llm forge` starts Forge as usual, with this module on the classpath. Each seat in the Constructed lobby then has an
**LLM** option beside Human and AI, for any format or variant the lobby offers. The seat plays like an AI seat whose
decisions go to the model; when the model cannot decide, a dialog asks you what to do (see above).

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
# log-dir = C:/forge-llm-logs
```

If the seat cannot start (no Anthropic key, a bad setting), Forge says why and the match does not start.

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
* `RunOptionsTest` - command-line parsing, seats, defaults, the plan switch.
* `NoBuiltInAiTest` - every question the engine can ask is answered without the built-in AI, and the module calls
  nothing of forge-ai but the two classes it extends.
* `LlmCompareTest`, `PricingTest` - the variant syntax, the comparison table, prices and the cost of a game.
* `LlmGameIntegrationTest` - complete games on the real engine: every offered action executes, the agent is
  never asked when only passing is possible, prompts/sessions/memory have the designed shape, and a throwing
  or garbage-answering agent degrades to the fixed defaults without wedging the game (`--on-failure default`); a failing
  model is tried again and then the person is asked, who can try again, decide, or concede; mulligans, mana and other
  choices reach the agent; a comparison plays every variant on the same games and reports a variant that cannot start.

## MVP limitations (by design, listed so they are not surprises)

* Mana: the "can you afford it" check that filters the action list is an estimate (each source counted as making its
  mana in one color it can make; a Signet or filter land for what it adds beyond its own cost). A spell that then
  cannot be paid is taken back by the engine and not offered again that turn.
* Card names ("name a card"): only cards the seat has seen in the game, and its own library, are offered.
* Sideboarding between games is not done.
* Only Constructed and Commander are set up by the runner/launcher (Oathbreaker, Brawl, Planechase, ... are not). Teams are not supported.
* A game with an LLM seat in the GUI has no "thinking" indicator beyond Forge's normal priority highlight.
* Card text in prompts comes from the card scripts (Oracle text).

## Things worth knowing about real models

* **Other players' AI simulations.** Opposing AIs that simulate copy the running game; `LobbyPlayerLlm` recognises
  such copies (created while the real game is live) and gives them the plain AI controller, so another player's
  look-ahead never reaches the model. What happens in those copies is that player's guess about the seat, never
  a decision of the real game.
* **Hidden information.** Prompts contain your own hand and public zones only; opponents' face-down cards
  are shown without ids, and cards you cannot look at (e.g. exiled face down by an opponent) are not
  subtracted from the "cards still in your library" list.
* **Prompt size.** The full prompt includes the whole match log (`LlmPlayerConfig.maxLogLines`, default
  unlimited). Cap it for very long games.
* **Wall-clock.** A simulated turn costs several agent calls; `maxConsultationsPerTurn` and the gate windows
  in `LlmPlayerConfig` are the knobs, and `decisionTimeoutSeconds` bounds each call.
