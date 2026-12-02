tp @a 511.5 125 500.5 0 24
say DXRMC_ROUTE border begin
scoreboard players set #step terrain_step 0
function terrain:edit
schedule function terrain:oit 200t replace
