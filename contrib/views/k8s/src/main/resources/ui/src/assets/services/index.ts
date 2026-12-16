import trinoIcon from './trino.svg';
import supersetIcon from './superset.svg';
import sqlAssistantIcon from './sql-assistant.svg';
import openmetadataIcon from './openmetadata.svg';
// Apache Polaris brandmark, from the Polaris site (apache/polaris site/static/favicons/favicon.svg, Apache-2.0).
import polarisIcon from './polaris.svg';
// Apache Ranger mark, from the Ranger Admin webapp of the ODP packages (apidocs/ranger-logo.svg, Apache-2.0), lettering removed.
import rangerIcon from './ranger.svg';
import genericIcon from './generic.svg';
import { API_BASE_URL } from '../../api/client';

export const SERVICE_ICONS: Record<string, string> = {
  TRINO: trinoIcon,
  SUPERSET: supersetIcon,
  'SQL-ASSISTANT': sqlAssistantIcon,
  OPENMETADATA: openmetadataIcon,
  POLARIS: polarisIcon,
  RANGER: rangerIcon,
};

/** Generic logo for any service the catalog knows nothing about (e.g. a custom drop-in chart). */
export const DEFAULT_SERVICE_ICON: string = genericIcon;

/**
 * Icon for a service key. A built-in service has its own logo; an add-on installed on the Ambari server
 * (definition.addon.icon) is served by the backend; anything else (a custom KDPS/services/<KEY>/service.json,
 * an add-on without an icon) gets the generic logo.
 */
export function serviceIcon(key: string | undefined | null, definition?: unknown): string {
  const builtIn = key ? SERVICE_ICONS[String(key).toUpperCase()] : undefined;
  if (builtIn) return builtIn;
  if (key && (definition as { addon?: { icon?: boolean } | null } | null | undefined)?.addon?.icon) {
    return `${API_BASE_URL}/services/${encodeURIComponent(String(key).toUpperCase())}/icon`;
  }
  return DEFAULT_SERVICE_ICON;
}
