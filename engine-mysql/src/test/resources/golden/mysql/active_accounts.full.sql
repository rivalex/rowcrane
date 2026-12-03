CREATE SQL SECURITY DEFINER VIEW `app`.`active_accounts` AS
select `app`.`accounts`.`id` AS `id`,`app`.`accounts`.`email` AS `email` from `app`.`accounts` where (`app`.`accounts`.`active` = 1)
WITH CASCADED CHECK OPTION;
