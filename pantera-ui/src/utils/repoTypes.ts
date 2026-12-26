/**
 * Single source of truth for repository type display.
 *
 * Each technology gets a unique color derived from its real logo/brand:
 *   Maven   — #C71A36 (red, from Maven logo)
 *   Docker  — #2496ED (blue, from Docker logo)
 *   npm     — #CB3837 (dark red, from npm logo) → shifted to #CC4444 to differ from Maven
 *   PyPI    — #3775A9 (blue) → shifted to #0C7C59 teal-green to differ from Docker
 *   Helm    — #0F1689 (navy, from Helm logo) → #277CC5 medium blue
 *   Go      — #00ADD8 (cyan, from Go logo)
 *   NuGet   — #6F42C1 (purple, from NuGet logo)
 *   Debian  — #D70751 (magenta, from Debian logo)
 *   RPM     — #EE0000 (red) → #E06020 to differ
 *   Conda   — #44A833 (green, from Anaconda logo)
 *   RubyGems— #E9573F (ruby red, from RubyGems logo) → #CC6699 pink
 *   Conan   — #6699CB (steel blue, from Conan logo)
 *   Hex     — #6E4A7E (purple, from Hex logo)
 *   PHP     — #777BB4 (lavender, from PHP logo)
 *   File    — #8B8B8B (gray)
 *   Binary  — #6B7280 (gray)
 *   Terraform — #844FBA (purple, from Terraform logo)
 */

interface TechInfo {
  label: string
  icon: string
  /** Hex color for the technology — used for dot/bar/accent */
  color: string
  /** Tailwind bg for icon container */
  bgClass: string
  /** Tailwind text for icon */
  textClass: string
}

const TECH_MAP: Record<string, TechInfo> = {
  maven:    { label: 'Maven',    icon: 'pi pi-box',    color: '#C71A36', bgClass: 'bg-[#C71A36]/10', textClass: 'text-[#C71A36]' },
  gradle:   { label: 'Gradle',   icon: 'pi pi-box',    color: '#02303A', bgClass: 'bg-[#02303A]/15', textClass: 'text-[#5A9A8C]' },
  docker:   { label: 'Docker',   icon: 'pi pi-server', color: '#2496ED', bgClass: 'bg-[#2496ED]/10', textClass: 'text-[#2496ED]' },
  npm:      { label: 'npm',      icon: 'pi pi-box',    color: '#CC4444', bgClass: 'bg-[#CC4444]/10', textClass: 'text-[#CC4444]' },
  pypi:     { label: 'PyPI',     icon: 'pi pi-box',    color: '#0C7C59', bgClass: 'bg-[#0C7C59]/10', textClass: 'text-[#0C7C59]' },
  helm:     { label: 'Helm',     icon: 'pi pi-box',    color: '#277CC5', bgClass: 'bg-[#277CC5]/10', textClass: 'text-[#277CC5]' },
  go:       { label: 'Go',       icon: 'pi pi-box',    color: '#00ADD8', bgClass: 'bg-[#00ADD8]/10', textClass: 'text-[#00ADD8]' },
  nuget:    { label: 'NuGet',    icon: 'pi pi-box',    color: '#6F42C1', bgClass: 'bg-[#6F42C1]/10', textClass: 'text-[#6F42C1]' },
  debian:   { label: 'Debian',   icon: 'pi pi-box',    color: '#D70751', bgClass: 'bg-[#D70751]/10', textClass: 'text-[#D70751]' },
  deb:      { label: 'Debian',   icon: 'pi pi-box',    color: '#D70751', bgClass: 'bg-[#D70751]/10', textClass: 'text-[#D70751]' },
  rpm:      { label: 'RPM',      icon: 'pi pi-box',    color: '#E06020', bgClass: 'bg-[#E06020]/10', textClass: 'text-[#E06020]' },
  conda:    { label: 'Conda',    icon: 'pi pi-box',    color: '#44A833', bgClass: 'bg-[#44A833]/10', textClass: 'text-[#44A833]' },
  gem:      { label: 'RubyGems', icon: 'pi pi-box',    color: '#CC6699', bgClass: 'bg-[#CC6699]/10', textClass: 'text-[#CC6699]' },
  conan:    { label: 'Conan',    icon: 'pi pi-box',    color: '#6699CB', bgClass: 'bg-[#6699CB]/10', textClass: 'text-[#6699CB]' },
  hexpm:    { label: 'Hex',      icon: 'pi pi-box',    color: '#6E4A7E', bgClass: 'bg-[#6E4A7E]/10', textClass: 'text-[#6E4A7E]' },
  php:      { label: 'PHP',      icon: 'pi pi-box',    color: '#777BB4', bgClass: 'bg-[#777BB4]/10', textClass: 'text-[#777BB4]' },
  terraform: { label: 'Terraform', icon: 'pi pi-box', color: '#844FBA', bgClass: 'bg-[#844FBA]/10', textClass: 'text-[#844FBA]' },
  file:     { label: 'File',     icon: 'pi pi-folder', color: '#8B8B8B', bgClass: 'bg-gray-500/10',  textClass: 'text-gray-400' },
  binary:   { label: 'Binary',   icon: 'pi pi-file',   color: '#6B7280', bgClass: 'bg-gray-500/10',  textClass: 'text-gray-400' },
}

const SUBTYPE_LABELS: Record<string, string> = {
  proxy: 'Proxy',
  group: 'Group',
}

const DEFAULT_TECH: TechInfo = {
  label: 'Unknown', icon: 'pi pi-box', color: '#6B7280',
  bgClass: 'bg-gray-500/10', textClass: 'text-gray-400',
}

/** Extract base type and subtype from raw repo type.
 *  Handles both hyphens (npm-proxy) and underscores (npm_proxy). */
function parseType(raw: string): { base: string; subtype: string | null } {
  const lower = (raw ?? 'unknown').toLowerCase()
  for (const sfx of Object.keys(SUBTYPE_LABELS)) {
    if (lower.endsWith(`-${sfx}`) || lower.endsWith(`_${sfx}`)) {
      return { base: lower.slice(0, -(sfx.length + 1)), subtype: sfx }
    }
  }
  return { base: lower, subtype: null }
}

/** Get technology info. */
export function getTechInfo(raw: string): TechInfo {
  const { base } = parseType(raw)
  return TECH_MAP[base] ?? DEFAULT_TECH
}

/** Base technology of a raw repo type (e.g. "npm-proxy" -> "npm"). */
export function repoTypeBase(raw: string): string {
  return parseType(raw).base
}

/** Technology label (e.g. "npm", "Maven", "Docker"). */
export function techLabel(raw: string): string {
  return getTechInfo(raw).label
}

/** Subtype label (e.g. "Proxy", "Group", "Local"). */
export function subtypeLabel(raw: string): string {
  const { subtype } = parseType(raw)
  return subtype ? SUBTYPE_LABELS[subtype] ?? 'Local' : 'Local'
}

/** Full label (e.g. "Maven Proxy"). */
export function repoTypeLabel(raw: string): string {
  const tech = techLabel(raw)
  const sub = subtypeLabel(raw)
  return sub ? `${tech} ${sub}` : tech
}

/** Base label only (for filters). */
export function repoTypeBaseLabel(raw: string): string {
  return techLabel(raw)
}

/** Icon class. */
export function repoTypeIcon(raw: string): string {
  return getTechInfo(raw).icon
}

/** Tailwind color classes for icon container: "bg-xxx/10 text-xxx". */
export function repoTypeColorClass(raw: string): string {
  const info = getTechInfo(raw)
  return `${info.bgClass} ${info.textClass}`
}

/** Hex color for the technology (for bars, dots, inline styles). */
export function repoTypeColor(raw: string): string {
  return getTechInfo(raw).color
}

/** PrimeVue Tag severity — not ideal for brand colors, use sparingly. */
export function repoTypeSeverity(raw: string): string {
  const { subtype } = parseType(raw)
  if (subtype === 'proxy') return 'info'
  if (subtype === 'group') return 'warn'
  return 'secondary'
}

/** An option of a select. The lists are arrays, not readonly tuples: PrimeVue types `options` as a mutable array. */
interface SelectOption<V> {
  readonly label: string
  readonly value: V
}

/** Filter dropdown options. */
export const REPO_TYPE_FILTERS: SelectOption<string | null>[] = [
  { label: 'All Types', value: null },
  { label: 'Maven',    value: 'maven' },
  { label: 'Docker',   value: 'docker' },
  { label: 'npm',      value: 'npm' },
  { label: 'PyPI',     value: 'pypi' },
  { label: 'Helm',     value: 'helm' },
  { label: 'Go',       value: 'go' },
  { label: 'Gradle',   value: 'gradle' },
  { label: 'NuGet',    value: 'nuget' },
  { label: 'Debian',   value: 'debian' },
  { label: 'RPM',      value: 'rpm' },
  { label: 'Conda',    value: 'conda' },
  { label: 'RubyGems', value: 'gem' },
  { label: 'Conan',    value: 'conan' },
  { label: 'Hex',      value: 'hexpm' },
  { label: 'PHP',      value: 'php' },
  { label: 'Terraform', value: 'terraform' },
  { label: 'File',     value: 'file' },
]

/** Mode filter options for the management page. */
export const REPO_MODE_FILTERS: SelectOption<'hosted' | 'proxy' | 'group' | null>[] = [
  { label: 'All modes', value: null },
  { label: 'Hosted', value: 'hosted' },
  { label: 'Proxy',  value: 'proxy' },
  { label: 'Group',  value: 'group' },
]

/** Mode label from the API field, falling back to the type suffix. */
export function repoModeLabel(mode: 'hosted' | 'proxy' | 'group' | undefined, raw: string): string {
  if (mode === 'proxy') return 'Proxy'
  if (mode === 'group') return 'Group'
  if (mode === 'hosted') return 'Hosted'
  const sub = subtypeLabel(raw)
  return sub === 'Local' ? 'Hosted' : sub
}

/** One-line description per base technology, shown on the create page's format cards. */
export const REPO_TYPE_DESCRIPTIONS: Record<string, string> = {
  maven:  'Java and Kotlin artifacts for Maven builds',
  gradle: 'Gradle module metadata and plugins',
  docker: 'OCI container images',
  npm:    'JavaScript packages for npm, yarn and pnpm',
  pypi:   'Python wheels and source distributions',
  go:     'Go modules served through GOPROXY',
  helm:   'Helm chart archives and index.yaml',
  nuget:  '.NET packages for dotnet and NuGet',
  deb:    'Debian and Ubuntu apt packages',
  rpm:    'RPM packages for yum and dnf',
  conda:  'Conda packages and channels',
  gem:    'Ruby gems',
  conan:  'C and C++ packages for Conan',
  hexpm:  'Elixir and Erlang packages for Hex',
  php:    'Composer packages for PHP',
  terraform: 'Terraform / OpenTofu registry proxy with cooldown and signature checks',
  file:   'Any file, served by path',
}

/** Create form options. */
export const REPO_TYPE_CREATE_OPTIONS: SelectOption<string>[] = [
  { label: 'Maven (Local)',    value: 'maven' },
  { label: 'Maven (Proxy)',    value: 'maven-proxy' },
  { label: 'Maven (Group)',    value: 'maven-group' },
  { label: 'Docker (Local)',   value: 'docker' },
  { label: 'Docker (Proxy)',   value: 'docker-proxy' },
  { label: 'Docker (Group)',   value: 'docker-group' },
  { label: 'npm (Local)',      value: 'npm' },
  { label: 'npm (Proxy)',      value: 'npm-proxy' },
  { label: 'npm (Group)',      value: 'npm-group' },
  { label: 'PyPI (Local)',     value: 'pypi' },
  { label: 'PyPI (Proxy)',     value: 'pypi-proxy' },
  { label: 'PyPI (Group)',     value: 'pypi-group' },
  { label: 'Go (Local)',        value: 'go' },
  { label: 'Go (Proxy)',        value: 'go-proxy' },
  { label: 'Go (Group)',        value: 'go-group' },
  { label: 'Gradle (Local)',    value: 'gradle' },
  { label: 'Gradle (Proxy)',    value: 'gradle-proxy' },
  { label: 'Gradle (Group)',    value: 'gradle-group' },
  { label: 'Helm (Local)',     value: 'helm' },
  { label: 'NuGet (Local)',    value: 'nuget' },
  { label: 'Debian (Local)',   value: 'deb' },
  { label: 'RPM (Local)',      value: 'rpm' },
  { label: 'Conda (Local)',    value: 'conda' },
  { label: 'RubyGems (Local)', value: 'gem' },
  { label: 'Conan (Local)',    value: 'conan' },
  { label: 'Hex (Local)',      value: 'hexpm' },
  { label: 'PHP (Local)',      value: 'php' },
  { label: 'PHP (Proxy)',      value: 'php-proxy' },
  { label: 'PHP (Group)',      value: 'php-group' },
  { label: 'Terraform (Proxy)', value: 'terraform-proxy' },
  { label: 'File (Local)',     value: 'file' },
  { label: 'File (Proxy)',     value: 'file-proxy' },
  { label: 'File (Group)',     value: 'file-group' },
]
