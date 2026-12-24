// @author kongweiguang

import Foundation
import XCTest
@testable import NnDeskIOSCore

final class WolPortValidationTests: XCTestCase {
    /// 空草稿沿用默认 9，非数字、越界和超大整数全部保留内联错误。
    func testDraftValidationPreservesEmptyDefaultAndRejectsInvalidInput() {
        XCTAssertEqual(WolPortValidator.validate(draft: "").port, 9)
        XCTAssertEqual(WolPortValidator.validate(draft: "   ").port, 9)
        XCTAssertEqual(WolPortValidator.validate(draft: "1").port, 1)
        XCTAssertEqual(WolPortValidator.validate(draft: " 4789 ").port, 4789)
        XCTAssertEqual(WolPortValidator.validate(draft: "65535").port, 65535)

        let invalid = [
            "abc",
            "0",
            "65536",
            "-1",
            "9.5",
            "1e3",
            "2147483648",
            "9999999999",
            "99999999999999999999",
        ]
        for draft in invalid {
            let result = WolPortValidator.validate(draft: draft)
            XCTAssertFalse(result.isValid, "Expected invalid WoL port: \(draft)")
            XCTAssertNil(result.port)
            XCTAssertEqual(result.errorMessage, WolPortValidator.rangeError)
        }
    }

    /// 桥接层同时校验范围与 Int32(exactly:)，证明超大输入返回错误而非运行时陷阱。
    func testRustBridgeUsesExactInt32AndRangeChecksWithoutTraps() throws {
        XCTAssertNil(try LiveRustMobileBackend.validatedCoreWolPort(nil))
        XCTAssertEqual(try LiveRustMobileBackend.validatedCoreWolPort(1), Int32(1))
        XCTAssertEqual(try LiveRustMobileBackend.validatedCoreWolPort(9), Int32(9))
        XCTAssertEqual(try LiveRustMobileBackend.validatedCoreWolPort(65_535), Int32(65_535))

        for port in [0, -1, 65_536, Int.max] {
            XCTAssertThrowsError(try LiveRustMobileBackend.validatedCoreWolPort(port)) { error in
                XCTAssertTrue(error.localizedDescription.contains("1...65535"))
            }
        }
        if let overflow = Int(exactly: Int64(2_147_483_648)) {
            XCTAssertThrowsError(try LiveRustMobileBackend.validatedCoreWolPort(overflow))
        }
    }
}
