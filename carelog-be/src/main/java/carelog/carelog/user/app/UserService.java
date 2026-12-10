package carelog.carelog.user.app;

import carelog.carelog.auth.app.UserPrincipal;
import carelog.carelog.user.web.dto.CustomerCreateRequest;
import carelog.carelog.user.web.dto.ManagerCreateRequest;
import carelog.carelog.user.web.dto.UserResponse;
import carelog.carelog.user.web.dto.UserUpdateRequest;

import java.util.List;
import java.util.UUID;

public interface UserService {
    UserResponse createManager(ManagerCreateRequest request);
    UserResponse createCustomer(CustomerCreateRequest request, UserPrincipal userDetails);
    UserResponse findUserByUserId(String userId, UserPrincipal requester);
    UserResponse findUserByEmail(String email, UserPrincipal requester);
    UserResponse updateUser(UUID publicId, UserUpdateRequest request, UserPrincipal requester);
    void deleteUser(UUID publicId, UserPrincipal requester);

    // ----- Customer 조회 -----
    List<UserResponse> findAllCustomers(String name);
}
