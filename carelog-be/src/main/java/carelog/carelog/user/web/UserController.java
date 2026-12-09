package carelog.carelog.user.web;

import carelog.carelog.auth.app.UserPrincipal;
import carelog.carelog.common.web.dto.response.ApiResponse;
import carelog.carelog.user.app.UserService;
import carelog.carelog.user.web.dto.UserResponse;
import carelog.carelog.user.web.dto.UserUpdateRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/users")
@RequiredArgsConstructor
public class UserController {

    private final UserService userService;

    // RPL-480: 옛 공개 가입 POST /users/managers는 제거했다. 가입 창구는 플랫폼 Core의
    // POST /api/v1/auth/carelog/registration 하나다. userService.createManager는 서비스 계층 테스트가 쓰므로 남긴다.

    @GetMapping("/user-id/{userId}")
    public ResponseEntity<ApiResponse<UserResponse>> findUserByUserId(@PathVariable String userId) {
        UserResponse userResponse = userService.findUserByUserId(userId);
        return ApiResponse.ok(userResponse);
    }

    @GetMapping("/email/{email}")
    public ResponseEntity<ApiResponse<UserResponse>> findUserByEmail(@PathVariable String email) {
        UserResponse response = userService.findUserByEmail(email);
        return ApiResponse.ok(response);
    }

    @PatchMapping("/{publicId}")
    public ResponseEntity<ApiResponse<UserResponse>> updateUser(
            @PathVariable UUID publicId, @Valid @RequestBody UserUpdateRequest request,
            @AuthenticationPrincipal UserPrincipal requester) {
        UserResponse response = userService.updateUser(publicId, request, requester);
        return ApiResponse.ok(response);
    }

    @DeleteMapping("/{publicId}")
    public ResponseEntity<Void> deleteUser(
            @PathVariable UUID publicId, @AuthenticationPrincipal UserPrincipal requester) {
        userService.deleteUser(publicId, requester);
        return ApiResponse.noContent();
    }

}
