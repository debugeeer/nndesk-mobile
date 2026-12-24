// @author kongweiguang

import Foundation

// MARK: - 「远程协助」口令拆填与「我的」自建服账号/偏好持久化扩展

extension ConsoleStore {
    public func updateAssistTicketDraft(_ raw: String) {
        assistTicketDraft = raw
        assistError = nil
        let parsed = backend?.parseAssistInput(raw) ?? AssistTicketParser.parse(raw)
        assistParsed = parsed
        if let pin = parsed.extractedPin, !pin.isEmpty {
            if let normTicket = parsed.normalizedTicket {
                assistTicketDraft = normTicket
            }
            assistCredentialDraft = AssistTicketParser.formatPinDisplay(pin)
            onToast?("已自动识别连接票据与验证码", .success)
        }
    }

    public func updateAssistCredentialDraft(_ raw: String) {
        assistCredentialDraft = raw
        assistError = nil
    }

    @discardableResult
    public func applyPastedAssistText(_ raw: String) -> Bool {
        let parsed = backend?.parseAssistInput(raw) ?? AssistTicketParser.parse(raw)
        assistParsed = parsed
        guard parsed.valid, let ticket = parsed.normalizedTicket ?? parsed.endpointId else {
            assistTicketDraft = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            assistError = parsed.errorMessage ?? "未识别到有效的分享口令"
            return false
        }
        assistTicketDraft = ticket
        if let pin = parsed.extractedPin, !pin.isEmpty {
            assistCredentialDraft = AssistTicketParser.formatPinDisplay(pin)
            onToast?("已自动识别连接票据与验证码", .success)
        } else {
            onToast?("已识别连接票据，请输入验证码", .info)
        }
        assistError = nil
        return true
    }

    public func applyRecentPeer(_ peer: RecentPeerItem) {
        assistTicketDraft = peer.ticketOrId
        assistParsed = backend?.parseAssistInput(peer.ticketOrId) ?? AssistTicketParser.parse(peer.ticketOrId)
        assistError = nil
    }

    public func toggleRecentPeerStar(endpointId: String) {
        guard let backend, let peer = recentPeers.first(where: { $0.endpointId == endpointId }) else { return }
        if let list = try? backend.saveRecentPeer(
            endpointId: peer.endpointId,
            displayName: peer.displayName,
            ticketOrId: peer.ticketOrId,
            os: peer.os,
            starred: !peer.starred
        ) {
            recentPeers = list
        }
    }

    public func removeRecentPeer(endpointId: String) {
        guard let backend else { return }
        if let list = try? backend.removeRecentPeer(endpointId: endpointId) {
            recentPeers = list
        }
    }

    public func clearRecentPeers() {
        try? backend?.clearRecentPeers()
        recentPeers = []
    }

    /// 归一化票据会剥离 PIN；仅复用身份匹配的已保存解析结果，避免旧票据污染新连接。
    func buildAssistConnectRequest(maxScreenFps: Int32) -> SessionConnectRequest? {
        let ticket = assistTicketDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !ticket.isEmpty else {
            assistError = "请输入伙伴电脑的 nnd1: 票据或节点 ID"
            return nil
        }
        var parsed = backend?.parseAssistInput(ticket) ?? AssistTicketParser.parse(ticket)
        if parsed.extractedPin == nil &&
            (assistParsed.normalizedTicket == ticket || assistParsed.endpointId == ticket) {
            parsed = assistParsed
        }
        let explicitKind: ConnectionAuthKind? = parsed.extractedPin == nil ? nil : .temporaryPin
        let resolvedAuth = ConnectionAuthKind.resolve(
            sameAccountTrusted: false,
            rawCredential: assistCredentialDraft,
            explicitKind: explicitKind
        )
        guard !resolvedAuth.normalizedCredential.isEmpty else {
            assistError = "请输入 6 位临时验证码或无人值守密码"
            return nil
        }
        return SessionConnectRequest(
            ticketOrEndpoint: parsed.normalizedTicket ?? ticket,
            deviceName: parsed.deviceName ?? "伙伴电脑",
            directAddrs: parsed.directAddrs,
            relayUrl: parsed.relayUrl,
            authKind: resolvedAuth.kind,
            credential: resolvedAuth.normalizedCredential,
            initialInteractionMode: settings.defaultInteractionMode,
            qualityPreset: settings.defaultQualityPreset,
            targetFps: Int32(settings.defaultTargetFps),
            audioEnabled: settings.audioEnabled,
            maxScreenFps: maxScreenFps,
            allowUnattendedFallback: resolvedAuth.allowUnattendedFallback
        )
    }

    func setAssistConnecting(_ v: Bool) { isConnectingAssist = v }
    func setAssistError(_ err: String?) { assistError = err }

    func recordRecentAssistConnection(from req: SessionConnectRequest) {
        guard let backend else { return }
        let ep = assistParsed.endpointId ?? req.ticketOrEndpoint
        if let list = try? backend.saveRecentPeer(
            endpointId: ep,
            displayName: req.deviceName,
            ticketOrId: req.ticketOrEndpoint,
            os: assistParsed.os,
            starred: nil
        ) {
            recentPeers = list
        }
    }

    // MARK: - 自建服账号与设置持久化

    private func normalizedAccountUrl(_ raw: String) -> String {
        normalizedRegistrationServerUrl(raw)
    }

    /// 当前输入 URL 对应的有效策略；草稿 URL 变化后自动回退 `.unknown`。
    public var effectiveRegistrationMode: RegistrationMode {
        let draft = normalizedAccountUrl(serverUrlDraft)
        guard !draft.isEmpty, probedServerUrl == draft else { return .unknown }
        if registrationErrorCode == RegistrationPolicy.registrationClosed { return .closed }
        if registrationErrorCode == RegistrationPolicy.inviteCodeInvalid { return .invite }
        return registrationMode
    }

    public var effectiveRegistrationErrorCode: String? {
        let draft = normalizedAccountUrl(serverUrlDraft)
        guard !draft.isEmpty, probedServerUrl == draft else { return nil }
        return registrationErrorCode
    }

    public func probeServer() async {
        guard let backend else { return }
        let url = normalizedAccountUrl(serverUrlDraft)
        let generation = accountAuthGeneration &+ 1
        accountAuthGeneration = generation
        // 新探测使旧认证失效；旧认证的 defer 不能把新操作的忙碌状态卡住。
        isAccountBusy = false
        guard !url.isEmpty else {
            registrationState = RegistrationPolicyState(generation: generation)
            isProbingServer = false
            serverProbe = nil
            accountError = "请填写自建服务器地址"
            return
        }
        registrationState = RegistrationPolicyState(
            normalizedUrl: url,
            generation: generation
        )
        isProbingServer = true
        accountError = nil
        serverProbe = nil
        defer {
            if registrationState.generation == generation {
                isProbingServer = false
            }
        }
        do {
            let probe = try await backend.probeServer(serverUrl: url)
            // Generation + normalized URL + current draft 三重校验，迟到的旧探测不得污染新服状态。
            guard accountAuthGeneration == generation,
                  registrationState.generation == generation,
                  registrationState.normalizedUrl == url,
                  normalizedAccountUrl(serverUrlDraft) == url else { return }
            serverProbe = probe
            registrationState = RegistrationPolicyState(
                normalizedUrl: url,
                mode: RegistrationMode.from(probe.registrationMode),
                generation: generation
            )
        } catch {
            guard accountAuthGeneration == generation,
                  registrationState.generation == generation,
                  registrationState.normalizedUrl == url,
                  normalizedAccountUrl(serverUrlDraft) == url else { return }
            serverProbe = nil
            registrationState = RegistrationPolicyState(
                normalizedUrl: url,
                generation: generation
            )
            accountError = LiveRustTypeMappers.describeError(error)
        }
    }

    public func loginAccount() async -> Bool {
        await performAccountAuth(isRegister: false)
    }

    public func registerAccount() async -> Bool {
        await performAccountAuth(isRegister: true)
    }

    public func syncAccountDevices() async {
        guard let backend, account.signedIn else { return }
        let identity = AccountIdentity(account)
        isAccountBusy = true
        accountError = nil
        defer { isAccountBusy = false }
        do {
            _ = try await backend.syncAccountDevices()
            guard AccountIdentity(account) == identity else { return }
            let refreshed = await reloadDeviceSnapshot(expectedIdentity: identity)
            guard AccountIdentity(account) == identity else { return }
            let latestAccount = backend.accountSnapshot()
            if AccountIdentity(latestAccount) == identity {
                account = latestAccount
            }
            if refreshed {
                onToast?("服务端同步完成，已同步 \(account.syncedHostCount) 台受控电脑", .success)
            } else {
                let message = "服务端同步完成，但本地列表刷新失败，请稍后重试"
                accountError = message
                onToast?(message, .warning)
            }
        } catch {
            if await handleSessionAuthFailureIfNeeded(error, expectedIdentity: identity) { return }
            accountError = LiveRustTypeMappers.describeError(error)
        }
    }

    public func logoutAccount() async -> Bool {
        guard let backend else { return false }
        isAccountBusy = true
        defer { isAccountBusy = false }
        do {
            let result = try await backend.logoutAccount()
            account = backend.accountSnapshot()
            devices = devices.filter { $0.discoverySource != .accountSync }
            moreDevices = moreDevices.filter(\.isLocal)
            reconcileSelectedDeviceInfo()
            _ = await reloadDeviceSnapshot()
            passwordDraft = ""
            if let message = result.errorMessage {
                accountError = message
                onToast?(message, .warning)
                return false
            }
            accountError = nil
            onToast?(result.successMessage, .info)
            return true
        } catch {
            accountError = LiveRustTypeMappers.describeError(error)
            return false
        }
    }

    public func updateSettings(_ mutate: (inout AppPreferences) -> Void) {
        var draft = settings
        mutate(&draft)
        // 普通偏好保存不得写回陈旧设备名，始终沿用本机只读投影里的权威名称。
        if let authoritative = LiveRustTypeMappers.authoritativeLocalDeviceName(from: moreDevices) {
            draft.deviceName = authoritative
        }
        if let backend, let saved = try? backend.saveSettings(draft) {
            settings = saved
        } else {
            settings = draft
        }
        syncSettingsDeviceNameFromLocalProjection()
    }

    public func exportDiagnosticLogs() -> String {
        backend?.exportDiagnosticLogs() ?? "nnDesk iOS Runtime Not Initialized"
    }

    /// 按搜索词（支持中文全拼如 `weixin`、首字母如 `wx`、英文原名与打开的窗口标题）过滤指定设备的快速启动列表，保持运行中应用置顶。
    public func filteredApps(for deviceId: String, query: String) -> [RemoteAppItem] {
        let merged = appsState(for: deviceId).mergedApps
        if let backend {
            return backend.filterRemoteApps(merged, query: query)
        }
        return RemoteAppSearchFilter.filter(merged, query: query)
    }

    /// 在「我的」页执行无目标本机网络环境体检（无需远端凭据即可检测 NAT/IPv6/TUN 并输出代理规则与 AI 排障提示词）。
    public func runLocalLinkDiagnosis() async {
        guard let backend, !isDiagnosingLocalLink else { return }
        isDiagnosingLocalLink = true
        localLinkDiagnosisError = nil
        defer { isDiagnosingLocalLink = false }
        do {
            localLinkDiagnosis = try await backend.diagnoseLocalLink()
        } catch {
            let reason = LiveRustTypeMappers.describeError(error)
            localLinkDiagnosisError = reason
            onToast?("网络体检失败：\(reason)", .warning)
        }
    }

    private func performAccountAuth(isRegister: Bool) async -> Bool {
        guard let backend else { return false }
        let url = normalizedAccountUrl(serverUrlDraft)
        let user = usernameDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !url.isEmpty, !user.isEmpty, !passwordDraft.isEmpty else {
            accountError = "请完整填写服务器地址、用户名与密码"
            return false
        }
        let generation = accountAuthGeneration &+ 1
        accountAuthGeneration = generation
        let previousRegistration = registrationState
        registrationState = RegistrationPolicyState(
            normalizedUrl: url,
            mode: previousRegistration.matches(url) ? previousRegistration.mode : .unknown,
            errorCode: previousRegistration.matches(url) ? previousRegistration.errorCode : nil,
            generation: generation
        )
        isProbingServer = false
        serverProbe = nil
        isAccountBusy = true
        accountError = nil
        defer {
            if accountAuthGeneration == generation {
                isAccountBusy = false
            }
        }
        let policy = effectiveRegistrationMode
        let invite = inviteCodeDraft.trimmingCharacters(in: .whitespacesAndNewlines)
        if isRegister {
            if policy == .closed {
                registrationState = RegistrationPolicyState(
                    normalizedUrl: url,
                    mode: .closed,
                    errorCode: RegistrationPolicy.registrationClosed,
                    generation: generation
                )
                accountError = RegistrationPolicy.recoveryMessage(
                    code: RegistrationPolicy.registrationClosed,
                    detail: "服务端健康探测已声明关闭注册"
                )
                return false
            }
            if policy == .invite && invite.isEmpty {
                accountError = "该服务器要求邀请码，请输入后重试"
                return false
            }
        }
        // open 不上传邀请码；unknown/legacy 保留可选值，invite 则必填。
        let requestInvite: String?
        if policy == .open || invite.isEmpty {
            requestInvite = nil
        } else {
            requestInvite = invite
        }
        do {
            let authenticated: AccountSnapshot
            if isRegister {
                authenticated = try await backend.registerAccount(
                    serverUrl: url,
                    username: user,
                    password: passwordDraft,
                    inviteCode: requestInvite
                )
            } else {
                authenticated = try await backend.loginAccount(serverUrl: url, username: user, password: passwordDraft)
            }
            guard accountAuthGeneration == generation,
                  registrationState.generation == generation,
                  normalizedAccountUrl(serverUrlDraft) == url else { return false }
            account = authenticated
            registrationState = RegistrationPolicyState(
                normalizedUrl: url,
                mode: registrationState.matches(url) ? registrationState.mode : policy,
                generation: generation
            )
            _ = await reloadDeviceSnapshot()
            guard accountAuthGeneration == generation,
                  registrationState.generation == generation,
                  normalizedAccountUrl(serverUrlDraft) == url else { return false }
            passwordDraft = ""
            onToast?("登录成功，已同步 \(account.syncedHostCount) 台受控电脑", .success)
            return true
        } catch {
            guard accountAuthGeneration == generation,
                  registrationState.generation == generation,
                  normalizedAccountUrl(serverUrlDraft) == url else { return false }
            let code = LiveRustTypeMappers.registrationErrorCode(error)
            if isRegister, let code {
                registrationState = RegistrationPolicyState(
                    normalizedUrl: url,
                    mode: code == RegistrationPolicy.registrationClosed ? .closed : .invite,
                    errorCode: code,
                    generation: generation
                )
            }
            let detail = LiveRustTypeMappers.describeError(error)
            accountError = isRegister
                ? RegistrationPolicy.recoveryMessage(code: code, detail: detail)
                : detail
            return false
        }
    }
}
