# NullPortals

Paper plugin (Minecraft 26.3, Java 25) that opens linked nether portals to a player or to coordinates in any dimension. You step in and come out standing inside the other portal.

## Commands

| Command | What it does |
|---|---|
| `/portal open <player>` | Portal in front of you and in front of the player |
| `/portal open <x> <y> <z> [overworld\|nether\|end\|world]` | Portal in front of you and at those coordinates (`~` works) |
| `/portal unlink` | Removes the nearest portal pair (or all you opened) and restores the blocks |

Permissions: `nullportals.open`, `nullportals.unlink` (default: op).

## Download

- Latest build: **Actions** tab → latest run → **Artifacts** → `NullPortals`
- Releases: push a tag (`git tag v1.0.0 && git push --tags`) and the jar appears under **Releases**

Put the jar in your server's `plugins/` folder.

## Build locally

    mvn package

The jar is `target/NullPortals.jar`.
