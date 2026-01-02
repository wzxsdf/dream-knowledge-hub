package jsu.weizixuan.firstdream.module.auth.mapper;

import jsu.weizixuan.firstdream.module.auth.pojo.entity.LoginLog;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface LoginLogMapper {

    int insert(LoginLog log);
}

