/**
 * LAN model proxy plane: stateless {@code sk-poco-...}-authenticated LLM forwarding for other
 * machines on the network.
 *
 * <p>Isolation contract: this package never reaches the control and mirror plane in
 * {@code com.claudecode.gateway}, session hosts, workspace files, or local tools. It depends
 * only on wire codecs and core value types; {@code LanProxyPlaneBoundaryTest} enforces the
 * import allowlist.
 */
package com.claudecode.gateway.lan;
