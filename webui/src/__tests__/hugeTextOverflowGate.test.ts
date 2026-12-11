import { describe, expect, it } from 'vitest'

const FILES = import.meta.glob(
  [
    '/src/global.css',
    '/src/views/InputBar.tsx',
    '/src/views/ConversationRoot.tsx',
    '/src/views/HeroHome.tsx',
    '/src/views/SubagentChatView.tsx',
    '/src/views/ShellDetailView.tsx',
    '/src/views/MessageItem.tsx',
    '/src/views/ToolCallRow.tsx',
    '/src/views/Sidebar.tsx',
    '/src/views/Sidebar.module.css',
    '/src/views/SubagentRow.module.css',
    '/src/views/GoalPlanDock.module.css',
    '/src/views/ModelsSection.module.css',
    '/src/views/PluginsSection.module.css',
    '/src/views/ProjectSettingsSection.module.css',
    '/src/views/CreateProjectModal.module.css',
    '/src/views/SettingsPanel.module.css',
    '/src/views/QueueDock.module.css',
    '/src/views/AttachmentStrip.tsx',
    '/src/views/CcConnectSection.tsx',
    '/src/views/LanGatewaySection.tsx',
    '/src/views/context/ContextCapabilitiesCard.module.css',
    '/src/views/context/CapabilityMoveModal.module.css',
    '/src/styles/*.local.module.css',
    '/vendor/ui-primitives/Modal.module.css',
    '/vendor/ui-primitives/Toast.module.css',
    '/vendor/ui-primitives/Tooltip.module.css',
    '/vendor/ui-primitives/HoverCard.module.css',
    '/vendor/ui-primitives/Menu.module.css',
    '/vendor/ui-primitives/user-text.module.css',
    '/vendor/ui-primitives/RiskConfirmation.module.css',
    '/vendor/ui-primitives/WebBlock.module.css',
    '/vendor/ui-primitives/markdown/MarkdownText.module.css',
    '/vendor/chat-styles/ChatView.module.css',
    '/vendor/chat-styles/ConversationRoot.module.css',
    '/vendor/chat-styles/HeroShell.module.css',
    '/vendor/chat-styles/InputBar.module.css',
    '/vendor/chat-styles/MessageItem.module.css',
    '/vendor/chat-styles/ReasoningRow.module.css',
    '/vendor/chat-styles/ToolRow.module.css',
    '/vendor/chat-styles/PermissionRow.module.css',
    '/vendor/chat-styles/WorkspaceBrowser.module.css',
    '/vendor/ui-trajectory/TrajectoryTable.module.css',
  ],
  { query: '?raw', import: 'default', eager: true },
) as Record<string, string>

function read(path: string): string {
  return FILES[path] ?? ''
}

function ruleBlocks(css: string, selectorRe: RegExp): string {
  const stripped = css.replace(/\/\*[\s\S]*?\*\//g, '')
  const matched: string[] = []
  const re = /([^{}]+)\{([^{}]*)\}/g
  let m: RegExpExecArray | null
  while ((m = re.exec(stripped)) !== null) {
    const sel = m[1]?.trim() ?? ''
    if (selectorRe.test(sel)) matched.push(m[2] ?? '')
  }
  return matched.join('\n')
}

describe('Phase 1 huge-text overflow & layout containment regression gate', () => {
  describe('P0: Composer, Approval/Sudo, Subagent/Shell, Modal, Toast', () => {
    it('InputBar wraps its grow surface inside vendored css.scroll', () => {
      const src = read('/src/views/InputBar.tsx')
      expect(src).toMatch(/className=\{css\.scroll\}[\s\S]*?className=\{css\.grow\}/)
    })

    it('ConversationRoot applies css.composerSeat in the default Chat view branch', () => {
      const src = read('/src/views/ConversationRoot.tsx')
      expect(src).not.toMatch(/<div\s+ref=\{composerRef\}>\{composer\}<\/div>/)
      expect(src).toMatch(/<div\s+ref=\{composerRef\}\s+className=\{css\.composerSeat\}>\{composer\}<\/div>/)
    })

    it('global.css provides a fallback --dsh-composer-text-max-height for HeroHome and RightPanel mounts', () => {
      const globalCss = read('/src/global.css')
      expect(globalCss).toMatch(/--dsh-composer-text-max-height\s*:\s*336px/)
    })

    it('SubagentChatView and ShellDetailView use defined ChatView css.scroll (not undefined css.scroller)', () => {
      const subagentSrc = read('/src/views/SubagentChatView.tsx')
      const shellSrc = read('/src/views/ShellDetailView.tsx')
      expect(subagentSrc).not.toMatch(/\bcss\.scroller\b/)
      expect(subagentSrc).not.toMatch(/\bcss\.backToBottom\b/)
      expect(subagentSrc).toMatch(/\bcss\.scroll\b/)
      expect(shellSrc).not.toMatch(/\bcss\.scroller\b/)
      expect(shellSrc).toMatch(/\bcss\.scroll\b/)
    })

    it('Modal caps dialog height to viewport, scrolls content, and wraps title/description', () => {
      const css = read('/vendor/ui-primitives/Modal.module.css')
      expect(ruleBlocks(css, /^\.dialog$/)).toMatch(/max-height\s*:/)
      expect(ruleBlocks(css, /^\.content$/)).toMatch(/overflow-y\s*:\s*auto/)
      expect(ruleBlocks(css, /^\.title$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
      expect(ruleBlocks(css, /^\.description$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })

    it('Toast caps banner height and wraps unbroken tokens in .text', () => {
      const css = read('/vendor/ui-primitives/Toast.module.css')
      expect(ruleBlocks(css, /^\.toast$/)).toMatch(/max-height\s*:/)
      expect(ruleBlocks(css, /^\.text$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })
  })

  describe('P1: Messages, Markdown, Tools, Trajectory, Sidebar, Docks, Settings', () => {
    it('User message .bubble has a vertical max-height scroll cap and unbroken-token wrapping', () => {
      const combined = read('/vendor/chat-styles/MessageItem.module.css') + '\n' + read('/src/styles/MessageItem.local.module.css')
      const bubble = ruleBlocks(combined, /^\.bubble$/)
      expect(bubble).toMatch(/max-height\s*:/)
      expect(bubble).toMatch(/overflow-y\s*:\s*auto/)
      expect(bubble).toMatch(/overflow-wrap\s*:\s*anywhere/)
    })

    it('Markdown inline code constrains max-width and wraps unbroken strings', () => {
      const css = read('/vendor/ui-primitives/markdown/MarkdownText.module.css')
      const inlineCode = ruleBlocks(css, /:not\(pre\)\s*>\s*code/)
      expect(inlineCode).toMatch(/max-width\s*:\s*100%/)
      expect(inlineCode).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })

    it('WebBlock .answer and ReasoningRow .thinkBody have vertical scroll caps', () => {
      const webCss = read('/vendor/ui-primitives/WebBlock.module.css')
      const answer = ruleBlocks(webCss, /^\.answer$/)
      expect(answer).toMatch(/max-height\s*:/)
      expect(answer).toMatch(/overflow-y\s*:\s*auto/)

      const reasoningCombined = read('/vendor/chat-styles/ReasoningRow.module.css') + '\n' + read('/src/styles/ReasoningRow.local.module.css')
      const thinkBody = ruleBlocks(reasoningCombined, /^\.thinkBody$/)
      expect(thinkBody).toMatch(/max-height\s*:/)
      expect(thinkBody).toMatch(/overflow-y\s*:\s*auto/)
    })

    it('ToolRow .root and .bodyWrap enforce min-width: 0', () => {
      const combined = read('/vendor/chat-styles/ToolRow.module.css') + '\n' + read('/src/styles/ToolRow.local.module.css')
      expect(ruleBlocks(combined, /^\.root$/)).toMatch(/min-width\s*:\s*0/)
      expect(ruleBlocks(combined, /^\.bodyWrap$/)).toMatch(/min-width\s*:\s*0/)
    })

    it('SubagentRow .progress has a vertical scroll cap and .transcriptDetail wraps unbroken text', () => {
      const css = read('/src/views/SubagentRow.module.css')
      const progress = ruleBlocks(css, /^\.progress$/)
      expect(progress).toMatch(/max-height\s*:/)
      expect(progress).toMatch(/overflow-y\s*:\s*auto/)
      expect(ruleBlocks(css, /^\.transcriptDetail$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })

    it('TrajectoryTable detail descriptions and attachment pre wrap/scroll cleanly', () => {
      const combined = read('/vendor/ui-trajectory/TrajectoryTable.module.css') + '\n' + read('/src/styles/TrajectoryTable.local.module.css')
      expect(ruleBlocks(combined, /\.schemaDescription/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
      expect(ruleBlocks(combined, /\.toolCatalogFullDescription/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
      expect(ruleBlocks(combined, /\.schemaName/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
      expect(ruleBlocks(combined, /\.attachmentDisclosure\s*>\s*pre/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)|overflow-x\s*:\s*auto/)
    })

    it('Sidebar .error caps height and searchStatus wraps long queries', () => {
      const sidebarCss = read('/src/views/Sidebar.module.css')
      const wbCss = read('/vendor/chat-styles/WorkspaceBrowser.module.css')
      const errorBlock = ruleBlocks(sidebarCss, /^\.error$/)
      expect(errorBlock).toMatch(/max-height\s*:/)
      expect(errorBlock).toMatch(/overflow-y\s*:\s*auto/)
      const searchStatus = ruleBlocks(wbCss + '\n' + sidebarCss, /\.searchStatus/)
      expect(searchStatus).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })

    it('GoalPlanDock .planStep and .planRaw wrap unbroken tokens', () => {
      const css = read('/src/views/GoalPlanDock.module.css')
      expect(ruleBlocks(css, /\.planStep/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
      expect(ruleBlocks(css, /^\.planRaw$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })

    it('RiskConfirmation warning and acknowledgement text wrap unbroken tokens', () => {
      const css = read('/vendor/ui-primitives/RiskConfirmation.module.css')
      expect(ruleBlocks(css, /\.warning\s+p/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
      expect(ruleBlocks(css, /\.acknowledgement\s+span/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })

    it('Settings cards & modals wrap/truncate long unbroken strings', () => {
      const permCss = read('/vendor/chat-styles/PermissionRow.module.css') + '\n' + read('/src/styles/PermissionRow.local.module.css')
      expect(ruleBlocks(permCss, /^\.desc$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
      expect(ruleBlocks(permCss, /^\.selector$/)).toMatch(/max-width\s*:/)

      const modelsCss = read('/src/views/ModelsSection.module.css')
      expect(ruleBlocks(modelsCss, /^\.entryName$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)|min-width\s*:\s*0/)

      const pluginsCss = read('/src/views/PluginsSection.module.css')
      expect(ruleBlocks(pluginsCss, /^\.shelfTitle$/)).toMatch(/text-overflow\s*:\s*ellipsis/)
      expect(ruleBlocks(pluginsCss, /^\.entryNameWrap$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)

      const settingsCss = read('/src/views/SettingsPanel.module.css')
      expect(ruleBlocks(settingsCss, /^\.empty$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)

      const projCss = read('/src/views/ProjectSettingsSection.module.css')
      expect(ruleBlocks(projCss, /^\.title$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)|text-overflow\s*:\s*ellipsis/)
      expect(ruleBlocks(projCss, /^\.itemDesc$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
      expect(ruleBlocks(projCss, /^\.error$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)

      const createProjCss = read('/src/views/CreateProjectModal.module.css')
      expect(ruleBlocks(createProjCss, /^\.folderList$/)).toMatch(/max-height\s*:/)
      expect(ruleBlocks(createProjCss, /^\.error$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })
  })

  describe('P2 & P3: Docks, Errors, Hero scroll safety, Tooltips, Menus, HoverCard, Context & Sections', () => {
    it('ChatView .openError wraps and caps vertical height', () => {
      const combined = read('/vendor/chat-styles/ChatView.module.css') + '\n' + read('/src/styles/ChatView.local.module.css')
      const openError = ruleBlocks(combined, /^\.openError$/)
      expect(openError).toMatch(/max-height\s*:/)
      expect(openError).toMatch(/overflow-y\s*:\s*auto/)
      expect(openError).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })

    it('QueueDock .dock caps vertical height with scroll', () => {
      const css = read('/src/views/QueueDock.module.css')
      const dock = ruleBlocks(css, /^\.dock$/)
      expect(dock).toMatch(/max-height\s*:/)
      expect(dock).toMatch(/overflow-y\s*:\s*auto/)
    })

    it('AttachmentStrip caps vertical height and InputBar .notice wraps unbroken strings', () => {
      const strip = read('/src/views/AttachmentStrip.tsx')
      expect(strip).toMatch(/maxHeight\s*:/)
      expect(strip).toMatch(/overflowY\s*:\s*['"]auto['"]/)

      const noticeCombined = read('/vendor/chat-styles/InputBar.module.css') + '\n' + read('/src/styles/InputBar.local.module.css')
      const notice = ruleBlocks(noticeCombined, /^\.notice$/)
      expect(notice).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })

    it('Hero scrollport uses safe centering so tall hero content never clips above scroll top 0', () => {
      const heroCombined = read('/vendor/chat-styles/HeroShell.module.css') + '\n' + read('/src/styles/HeroShell.local.module.css')
      expect(heroCombined).toMatch(/align-items\s*:\s*safe center/)
    })

    it('Tooltip .bubble caps height and clips overflow', () => {
      const css = read('/vendor/ui-primitives/Tooltip.module.css')
      const bubble = ruleBlocks(css, /^\.bubble$/)
      expect(bubble).toMatch(/max-height\s*:/)
      expect(bubble).toMatch(/overflow\s*:\s*(hidden|auto)/)
    })

    it('Menu .submenu caps width without clipping ::before hover bridge, .submenuScroll scrolls, and .label/.searchStatus wrap', () => {
      const combined = read('/vendor/ui-primitives/Menu.module.css') + '\n' + read('/src/styles/Menu.local.module.css')
      const submenu = ruleBlocks(combined, /^\.submenu$/)
      expect(submenu).toMatch(/max-width\s*:/)
      expect(submenu).not.toMatch(/overflow-y\s*:\s*auto/)
      const submenuScroll = ruleBlocks(combined, /^\.submenuScroll$/)
      expect(submenuScroll).toMatch(/max-height\s*:/)
      expect(submenuScroll).toMatch(/overflow-y\s*:\s*auto/)
      expect(ruleBlocks(combined, /^\.label$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
      expect(ruleBlocks(combined, /^\.searchStatus$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })

    it('ContextCapabilitiesCard errors and CapabilityMoveModal .error cap height / wrap unbroken text', () => {
      const capCss = read('/src/views/context/ContextCapabilitiesCard.module.css')
      expect(ruleBlocks(capCss, /^\.detailError$/)).toMatch(/max-height\s*:/)
      expect(ruleBlocks(capCss, /^\.errorBanner$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
      expect(ruleBlocks(capCss, /^\.errorBanner$/)).toMatch(/max-height\s*:/)

      const moveCss = read('/src/views/context/CapabilityMoveModal.module.css')
      expect(ruleBlocks(moveCss, /^\.error$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })

    it('CcConnectSection and LanGatewaySection constrain long titles, errors, and model filter buttons', () => {
      const ccSrc = read('/src/views/CcConnectSection.tsx')
      expect(ccSrc).toMatch(/session_title[\s\S]*?overflowWrap|overflowWrap[\s\S]*?session_title/)
      expect(ccSrc).toMatch(/last_error[\s\S]*?maxHeight|maxHeight[\s\S]*?last_error/)

      const lanSrc = read('/src/views/LanGatewaySection.tsx')
      expect(lanSrc).toMatch(/textOverflow\s*:\s*['"]ellipsis['"]/)
    })

    it('HoverCard caps height/width and user-text .refChip allows wrapping unbroken tokens', () => {
      const hoverCss = read('/vendor/ui-primitives/HoverCard.module.css')
      expect(ruleBlocks(hoverCss, /^\.card$/)).toMatch(/max-height\s*:/)
      expect(ruleBlocks(hoverCss, /^\.fitContent$/)).toMatch(/max-width\s*:/)

      const userTextCss = read('/vendor/ui-primitives/user-text.module.css')
      expect(ruleBlocks(userTextCss, /^\.refChip$/)).toMatch(/overflow-wrap\s*:\s*(anywhere|break-word)/)
    })
  })
})
