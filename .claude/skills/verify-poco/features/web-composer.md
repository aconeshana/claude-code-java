# Web composer controls

The composer carries three chips that change how the next turn runs: the permission-mode chip (the web counterpart of the TUI's Shift+Tab cycle), the model and effort chip, and the command menu button. Changing one of them takes effect on the next turn and is visible in the persisted session.

## Sub-features

- `composer-model` — the model chip opens a menu listing models and reasoning efforts for the current model; choosing one updates the chip label.
- `composer-effort` — the effort row in the same menu sets the reasoning effort; unknown effort for a model shows the menu's empty-effort notice.
- `composer-permission` — the permission chip shows the current short title and opens the mode menu; a risky mode asks for an explicit acknowledgement before switching.
- `composer-menu` — the `+`/command button opens the same command list the `/` token opens; `/` typed in the composer opens it too.
- `composer-send` — the primary button is `发送` while idle and `停止` while a turn is running.

## How to get to it (user POV)

- Hover the composer row (the chips sit under the text box, next to the hint text).
- Click the permission chip (label `权限模式` or the active mode's short title).
- Click the model chip (accessible name `模型与推理等级`).
- Click `命令与技能菜单` (the plus button), or type `/` in the composer.
- Click the primary button labelled `发送`, or `停止` while a turn runs.

## Driving it with web_drive.py

Preconditions:

- `doctor.py` passes for `$RUN` with `--web`.
- Chrome is attached to the gateway URL (`web_drive.py start`) and the composer exists.
- A session is selected so the chips are enabled; on the hero screen they edit the draft instead.

- **Read the permission chip.** Run:

  ```bash
  H=.claude/skills/verify-poco/helpers/web_drive.py
  python3 $H --state "$RUN/web.json" eval \
    "document.querySelector('button[aria-haspopup=\"menu\"][aria-label^=\"权限模式\"]')?.innerText"
  ```

  It prints a short title (`默认` by default). Dump it to `$RUN/evidence/composer-permission-before.txt`.

- **Switch it.** Click the chip, then click the row for `计划模式`, and read the chip again. It now reads `计划模式`. Dump `composer-permission-after.txt`. If the target is `跳过权限确认`, a confirmation dialog appears; check `我已知晓此模式的风险` and click `切换`, and note in the proof that the dialog was required.

- **Open the model menu.** Click `button[aria-label="模型与推理等级"]` and wait for the menu. Dump the menu text to `composer-model-menu.txt`. It lists `模型` rows and an `推理等级` section.

- **Change effort.** Pick a non-default effort row and re-read the chip label. Dump `composer-effort.txt`. The chip label changes to reflect the chosen effort, and the choice survives reopening the menu.

- **Command menu.** Click `button[aria-label="命令与技能菜单"]` and wait for the menu; dump `composer-commands.txt`. It contains command rows from the gateway catalogue. Close with Escape, type `/` in the composer, and confirm the same menu opens.

- **Send button states.** With an empty composer, the primary button is present and disabled. Type a prompt; it becomes enabled. Send it; its accessible name becomes `停止` until the turn settles, then returns to `发送`.

- **Proof.** `composer-permission-before.txt`, `composer-permission-after.txt`, `composer-model-menu.txt`, `composer-effort.txt`, `composer-commands.txt`, plus one screenshot of the open menus.

## Gotchas

- The chips render only in a conversation (`interactive`), not on the hero screen; on the hero they set a draft and the labels differ. Start from a session.
- Bypass permission is refused unless the daemon was started with `--dangerously-skip-permissions`; the row is disabled and says so. Record that, do not try to click through it.
- The menus are not native `<select>` elements. They are portaled popups; wait for the popup content by text, not by a `select` option list.
- Clicking the trigger while a turn is running does not switch anything: the chip is disabled while `busy`. Let the turn settle first.
- The menu is portaled to the document body, so a selector scoped under the composer will not find its rows.
- Effort choices depend on the model. Switching the model can clear a previously chosen effort; assert the chip after the model change, not before.
