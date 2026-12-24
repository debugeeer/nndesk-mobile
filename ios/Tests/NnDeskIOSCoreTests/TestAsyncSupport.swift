// @author kongweiguang

import Foundation
import XCTest

/// 跨 Actor 的调用计数器，避免并发测试直接读写可变整数。
actor CallCounter {
    private var value = 0

    func next() -> Int {
        value += 1
        return value
    }

    var current: Int { value }
}

/// 可精确暂停和释放的异步闸门，用于确定性编排旧请求与新状态的先后顺序。
actor TestGate<Value: Sendable> {
    private var continuation: CheckedContinuation<Value, Error>?
    private var waiting = false

    var isWaiting: Bool { waiting }

    func suspend() async throws -> Value {
        waiting = true
        return try await withCheckedThrowingContinuation { continuation in
            self.continuation = continuation
        }
    }

    func resume(with value: Value) {
        continuation?.resume(returning: value)
        continuation = nil
    }
}

/// 以让步轮询替代固定睡眠，等待闸门真正进入挂起状态。
func waitForGate<Value: Sendable>(_ gate: TestGate<Value>) async {
    for _ in 0..<400 {
        if await gate.isWaiting { return }
        await Task.yield()
    }
    XCTFail("等待异步门闩超时")
}

/// 在 MainActor 上等待状态条件，超时明确失败，避免并发断言依赖调度运气。
@MainActor
func waitUntil(
    timeoutTicks: Int = 800,
    _ condition: @MainActor () -> Bool
) async {
    for _ in 0..<timeoutTicks {
        if condition() { return }
        await Task.yield()
    }
    XCTFail("等待异步条件超时")
}
